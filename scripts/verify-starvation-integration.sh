#!/usr/bin/env bash
# Fase 2 (D-33): integracao leve do agente real com parallel() + sleep longo + kill abrupto.
# Gera JFR sem shutdown limpo, roda report/gate e valida campos aditivos e o gate padrao.
set -euo pipefail

if [ "$#" -lt 1 ]; then
  echo "usage: $0 <jdk-home> [out-dir]" >&2
  exit 2
fi
JDK_HOME="$1"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
OUT_DIR="${2:-${TMPDIR:-/tmp}/cpd-starvation-integration}"
mkdir -p "$OUT_DIR/classes"

JAVA="$JDK_HOME/bin/java"
JAVAC="$JDK_HOME/bin/javac"
if [ ! -x "$JAVA" ] || [ ! -x "$JAVAC" ]; then
  echo "JDK not found or incomplete: $JDK_HOME" >&2
  exit 3
fi

MVN="${MVN:-./mvnw}"
if [ ! -f "$MVN" ]; then MVN="mvn"; fi

if [ "${SKIP_BUILD:-false}" != "true" ]; then
  JAVA_HOME="$JDK_HOME" "$MVN" -q -B -DskipTests package
fi

PROJECT_VERSION="$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' "$ROOT/pom.xml" | head -1 | tr -d '\r')"
AGENT_JAR="$ROOT/agent/target/commonpool-doctor-agent-$PROJECT_VERSION.jar"
CLI_JAR="$ROOT/cli/target/commonpool-doctor-cli-$PROJECT_VERSION.jar"
[ -f "$AGENT_JAR" ] || { echo "FAIL: agent jar ausente: $AGENT_JAR" >&2; exit 4; }
[ -f "$CLI_JAR" ] || { echo "FAIL: cli jar ausente: $CLI_JAR" >&2; exit 4; }

if command -v cygpath >/dev/null 2>&1; then
  SEP=';'
  CLI_CP="$(cygpath -w "$CLI_JAR")"
  AGENT_CP="$(cygpath -w "$AGENT_JAR")"
  OUT_WIN="$(cygpath -w "$OUT_DIR")"
else
  SEP=':'
  CLI_CP="$CLI_JAR"
  AGENT_CP="$AGENT_JAR"
  OUT_WIN="$OUT_DIR"
fi

cat > "$OUT_DIR/StarvationApp.java" <<'JAVA'
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** Dispara parallel() no commonPool com sleep longo (sem retorno) para simular o problema real. */
public class StarvationApp {
    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "app-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.schedule(() -> {
            long sum = IntStream.range(0, n).parallel().mapToLong(i -> {
                try {
                    Thread.sleep(60000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return i;
            }).sum();
            System.out.println("sum=" + sum);
        }, 200, TimeUnit.MILLISECONDS);
        Thread.sleep(60000L);
    }
}
JAVA
"$JAVAC" -d "$OUT_DIR/classes" "$OUT_DIR/StarvationApp.java"

rm -f "$OUT_DIR/agent.jfr" "$OUT_DIR/agent.jfr.tmp" "$OUT_DIR/report.json" "$OUT_DIR/report.txt" \
      "$OUT_DIR/gate-default.txt" "$OUT_DIR/gate-allow.txt" "$OUT_DIR/app.out" "$OUT_DIR/app.err"

"$JAVA" -Xmx256m \
  "-javaagent:$AGENT_CP=jfr.file=$OUT_WIN/agent.jfr,jfr.dumpPeriod=200ms,starvation.interval=100ms,starvation.minDuration=400ms,starvation.maxEventInterval=400ms" \
  -cp "$OUT_WIN/classes" StarvationApp 8 > "$OUT_DIR/app.out" 2> "$OUT_DIR/app.err" &
APP_PID=$!
sleep 3
kill -9 "$APP_PID" 2>/dev/null || taskkill //F //PID "$APP_PID" >/dev/null 2>&1 || true
wait "$APP_PID" 2>/dev/null || true
sleep 0.3

CP="$CLI_CP${SEP}$AGENT_CP"
JFR_ARG="$OUT_WIN/agent.jfr"

"$JAVA" -cp "$CP" dev.commonpooldoctor.cli.Main report "$JFR_ARG" --requests -o "$OUT_WIN/report.txt"
"$JAVA" -cp "$CP" dev.commonpooldoctor.cli.Main report "$JFR_ARG" --requests --format json -o "$OUT_WIN/report.json"

set +e
"$JAVA" -cp "$CP" dev.commonpooldoctor.cli.Main gate "$JFR_ARG" > "$OUT_DIR/gate-default.txt" 2> "$OUT_DIR/gate-default.err"
GATE_DEFAULT=$?
"$JAVA" -cp "$CP" dev.commonpooldoctor.cli.Main gate "$JFR_ARG" --allow-starvation > "$OUT_DIR/gate-allow.txt" 2> "$OUT_DIR/gate-allow.err"
GATE_ALLOW=$?
set -e

fail() { echo "FAIL: $*" >&2; exit 1; }
grep -q '"starvationConfirmed": 1' "$OUT_DIR/report.json" || fail "starvationConfirmed != 1"
grep -q '"confirmationSource": "sampler"' "$OUT_DIR/report.json" || fail "confirmationSource != sampler"
grep -q '"blockedStacks": \["ForkJoinPool.commonPool-worker-' "$OUT_DIR/report.json" || fail "blockedStacks vazio"
grep -qE '"partialTasks": [1-9]' "$OUT_DIR/report.json" || fail "partialTasks == 0"
grep -q '"requestContext": "none"' "$OUT_DIR/report.json" || fail "requestContext esperado none"
grep -q 'fonte=sampler' "$OUT_DIR/report.txt" || fail "texto sem fonte=sampler"
[ "$GATE_DEFAULT" -eq 1 ] || fail "gate padrao deveria falhar (exit 1), veio $GATE_DEFAULT"
grep -q 'FAIL  starvationConfirmed:' "$OUT_DIR/gate-default.txt" || fail "gate padrao sem linha starvationConfirmed"
grep -q 'gate: FAIL' "$OUT_DIR/gate-default.txt" || fail "gate padrao sem gate: FAIL"
[ "$GATE_ALLOW" -eq 0 ] || fail "gate --allow-starvation deveria passar (exit 0), veio $GATE_ALLOW"
grep -q 'commonpool-doctor report' "$OUT_DIR/gate-allow.txt" || fail "--allow-starvation nao voltou ao comportamento antigo"

echo "OK: integracao starvation (parallel+sleep+kill abrupto) validada em $OUT_DIR"
grep -E 'starvationEpisodes|starvationConfirmed|partialTasks|confirmationSource' "$OUT_DIR/report.json" | head -3 || true
cat "$OUT_DIR/gate-default.txt"
