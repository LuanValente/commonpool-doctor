#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -lt 2 ]; then
  echo "usage: $0 <jdk-home> <label>" >&2
  exit 2
fi

JDK_HOME="$1"
LABEL="$2"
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

AGENT_JAR="$ROOT/agent/target/commonpool-doctor-agent-$PROJECT_VERSION.jar"
DEMO_JAR="$ROOT/demo/target/commonpool-doctor-demo-$PROJECT_VERSION.jar"
OUT="$ROOT/reports/m0/$LABEL"
rm -rf "$OUT"
mkdir -p "$OUT"

{
  echo "== java -version =="
  "$JAVA" -version 2>&1
} | tee "$OUT/jdk-version.txt"

LOG="$OUT/attach-target.log"
"$JAVA" -Xlog:exceptions=info \
  -cp "$DEMO_JAR" demo.FixtureMain --preload-forkjoin --wait-ms=4000 --allow-uninstrumented \
  > "$LOG" 2>&1 &
BG_PID=$!

PID=""
for _ in $(seq 1 100); do
  PID="$(sed -n 's/^PID=//p' "$LOG" 2>/dev/null | head -1 | tr -d '\r' || true)"
  if [ -n "$PID" ]; then break; fi
  sleep 0.1
done
if [ -z "$PID" ]; then
  echo "FAIL: target PID not found in $LOG" >&2
  cat "$LOG" >&2 || true
  kill "$BG_PID" 2>/dev/null || true
  exit 4
fi

set +e
"$JAVA" --add-modules jdk.attach -cp "$DEMO_JAR" demo.AttachTool "$PID" "$AGENT_JAR" > "$OUT/attach-tool.txt" 2>&1
ATTACH_RC=$?
wait "$BG_PID"
TARGET_RC=$?
set -e

echo "attach exit=$ATTACH_RC target exit=$TARGET_RC" | tee "$OUT/attach-exit.txt"
echo "--- attach tool ---"
cat "$OUT/attach-tool.txt"
echo "--- target log ---"
cat "$LOG"

if [ "$ATTACH_RC" -ne 0 ]; then
  echo "FAIL: AttachTool exit code $ATTACH_RC" >&2
  exit "$ATTACH_RC"
fi
if [ "$TARGET_RC" -ne 0 ]; then
  echo "FAIL: target exit code $TARGET_RC" >&2
  exit "$TARGET_RC"
fi
if ! grep -q "mode=MAP" "$LOG"; then
  echo "FAIL: banner sem mode=MAP depois do attach" >&2
  exit 5
fi
if ! grep -q "MDC intacto: true" "$LOG"; then
  echo "FAIL: MDC nao ficou intacto no attach" >&2
  exit 6
fi
if grep -q "Exception in thread" "$LOG"; then
  echo "FAIL: excecao nao capturada no attach" >&2
  exit 7
fi
UNEXPECTED="$(grep "\[exceptions\] Exception" "$LOG" | grep -v "java/lang/NoSuchMethodError" || true)"
if [ -n "$UNEXPECTED" ]; then
  echo "FAIL: excecao inesperada no -Xlog do attach:" >&2
  echo "$UNEXPECTED" >&2
  exit 7
fi
if grep "\[exceptions\]" "$LOG" | grep -q "commonpooldoctor"; then
  echo "FAIL: excecao com origem em classe do agente no -Xlog do attach" >&2
  exit 7
fi
NSME="$(grep -c "\[exceptions\] Exception <a 'java/lang/NoSuchMethodError'" "$LOG" || true)"
echo "-Xlog:exceptions=info (attach): 0 excecoes do agente; $NSME NoSuchMethodError internos do JDK (MethodHandle linkage, capturados)" \
  | tee "$OUT/exceptions-summary.txt"

echo "ATTACH OK [$LABEL] mode=MAP"
