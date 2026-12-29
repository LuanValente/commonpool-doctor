#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -lt 2 ]; then
  echo "usage: $0 <jdk-home> <label> [--skip-build]" >&2
  exit 2
fi

JDK_HOME="$1"
LABEL="$2"
shift 2
SKIP_BUILD=false
for arg in "$@"; do
  if [ "$arg" = "--skip-build" ]; then SKIP_BUILD=true; fi
done

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

PROJECT_VERSION="$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' "$ROOT/pom.xml" | head -1 | tr -d '\r')"
if [ -z "$PROJECT_VERSION" ]; then
  echo "FAIL: project version not found in $ROOT/pom.xml" >&2
  exit 4
fi

JAVA="$JDK_HOME/bin/java"
JAVAP="$JDK_HOME/bin/javap"
if [ ! -x "$JAVA" ] || [ ! -x "$JAVAP" ]; then
  echo "JDK not found or incomplete: $JDK_HOME" >&2
  exit 3
fi

MVN="${MVN:-./mvnw}"
if [ ! -f "$MVN" ]; then MVN="mvn"; fi

if [ "$SKIP_BUILD" = false ]; then
  JAVA_HOME="$JDK_HOME" "$MVN" -q -DskipTests package
fi

AGENT_JAR="$ROOT/agent/target/commonpool-doctor-agent-$PROJECT_VERSION.jar"
DEMO_JAR="$ROOT/demo/target/commonpool-doctor-demo-$PROJECT_VERSION.jar"
OUT="$ROOT/reports/m0/$LABEL"
rm -rf "$OUT"
mkdir -p "$OUT/transformed/java/util/concurrent"

{
  echo "== java -version =="
  "$JAVA" -version 2>&1
  echo "== javac -version =="
  "$JDK_HOME/bin/javac" -version 2>&1 || true
} | tee "$OUT/jdk-version.txt"

set +e
"$JAVA" -Xlog:exceptions=info \
  -javaagent:"$AGENT_JAR" \
  -Dcommonpool.doctor.dump.dir="$OUT/transformed" \
  -cp "$DEMO_JAR" demo.FixtureMain \
  > "$OUT/demo-stdout.txt" 2> "$OUT/demo-stderr.txt"
RC=$?
set -e

echo "demo exit=$RC" | tee "$OUT/demo-exit.txt"
echo "--- demo stdout ---"
cat "$OUT/demo-stdout.txt"
echo "--- demo stderr ---"
cat "$OUT/demo-stderr.txt"

if [ "$RC" -ne 0 ]; then
  echo "FAIL: demo exit code $RC" >&2
  exit "$RC"
fi

if ! grep -q "mode=FIELD" "$OUT/demo-stderr.txt"; then
  echo "FAIL: banner sem mode=FIELD" >&2
  exit 4
fi

ITEMS="$(grep -c "viu snapshot TraceSnapshot" "$OUT/demo-stdout.txt" || true)"
if [ "$ITEMS" -ne 8 ]; then
  echo "FAIL: esperado 8 linhas com snapshot TraceSnapshot, encontrado $ITEMS" >&2
  exit 5
fi

if ! grep -q "MDC intacto: true" "$OUT/demo-stdout.txt"; then
  echo "FAIL: MDC da thread do request nao ficou intacto" >&2
  exit 6
fi

if grep -q "Exception in thread" "$OUT/demo-stdout.txt" "$OUT/demo-stderr.txt"; then
  echo "FAIL: excecao nao capturada na demo" >&2
  exit 7
fi

# -Xlog:exceptions=info no JDK 21 loga tambem excecoes internas do JDK que sao
# capturadas (linkage de MethodHandle/lambda/record vira NoSuchMethodError
# transitorio em linkResolver.cpp). Exigimos que so esse tipo conhecido apareca,
# e que nenhuma origem seja classe do agente.
UNEXPECTED="$(grep "\[exceptions\] Exception" "$OUT/demo-stdout.txt" "$OUT/demo-stderr.txt" \
  | grep -v "java/lang/NoSuchMethodError" || true)"
if [ -n "$UNEXPECTED" ]; then
  echo "FAIL: -Xlog:exceptions=info mostrou excecao inesperada:" >&2
  echo "$UNEXPECTED" >&2
  exit 7
fi
if grep "\[exceptions\]" "$OUT/demo-stdout.txt" "$OUT/demo-stderr.txt" | grep -q "commonpooldoctor"; then
  echo "FAIL: excecao com origem em classe do agente no -Xlog" >&2
  exit 7
fi
NSME="$(grep -c "\[exceptions\] Exception <a 'java/lang/NoSuchMethodError'" "$OUT/demo-stdout.txt" || true)"
echo "-Xlog:exceptions=info: 0 excecoes do agente; $NSME NoSuchMethodError internos do JDK (MethodHandle linkage, capturados)" \
  | tee "$OUT/exceptions-summary.txt"
{
  echo "=== todas as linhas [exceptions] Exception (resumo) ==="
  grep "\[exceptions\] Exception" "$OUT/demo-stdout.txt" "$OUT/demo-stderr.txt" \
    | sed "s/.*Exception </Exception </" | sed "s/{.*//" | sort | uniq -c || true
} >> "$OUT/exceptions-summary.txt"
# Prova de que o agente nao aparece como origem de excecao: o log -Xlog nao
# registra stack trace completo; a checagem forte e nao haver classe do agente
# nas linhas de throw site e a app terminar com exit 0.

DUMPED="$OUT/transformed/java/util/concurrent/ForkJoinTask.class"
"$ROOT/scripts/verify-schema.sh" "$JAVAP" "java.util.concurrent.ForkJoinTask" "$DUMPED" \
  | tee "$OUT/javap-schema.txt"

# Guarda a saída completa do javap -p (original e transformada) no relatório.
{
  echo "=== javap -p java.util.concurrent.ForkJoinTask (original) ==="
  "$JAVAP" -p "java.util.concurrent.ForkJoinTask"
  echo
  echo "=== javap -p ForkJoinTask.class (transformada) ==="
  "$JAVAP" -p "$DUMPED"
  echo
  echo "=== javap -v flags do campo \$cpd\$ctx ==="
  "$JAVAP" -p -v "$DUMPED" | sed 's/\r$//' | grep -A2 '\$cpd\$ctx;' | head -20
} > "$OUT/javap-field.txt" 2>&1

echo "M0 OK [$LABEL]"
