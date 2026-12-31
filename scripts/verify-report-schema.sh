#!/usr/bin/env bash
# Gera um dump JFR com a demo + agente, roda o CLI em JSON (report e --requests)
# e valida contra cli/src/main/resources/dev/commonpooldoctor/cli/report-schema-v1.json.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

PYTHON="${PYTHON:-python3}"
if [ -n "${JAVA_HOME:-}" ]; then
  JAVA="$JAVA_HOME/bin/java"
else
  JAVA="java"
fi

VERSION="$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' "$ROOT/pom.xml" | head -1 | tr -d '\r')"
if [ -z "$VERSION" ]; then
  echo "FAIL: project version not found in $ROOT/pom.xml" >&2
  exit 4
fi

AGENT_JAR="$ROOT/agent/target/commonpool-doctor-agent-$VERSION.jar"
CLI_JAR="$ROOT/cli/target/commonpool-doctor-cli-$VERSION.jar"
DEMO_JAR="$ROOT/demo/target/commonpool-doctor-demo-$VERSION.jar"
SCHEMA="$ROOT/cli/src/main/resources/dev/commonpooldoctor/cli/report-schema-v1.json"
for f in "$AGENT_JAR" "$CLI_JAR" "$DEMO_JAR" "$SCHEMA"; do
  if [ ! -f "$f" ]; then
    echo "FAIL: missing artifact $f (run ./mvnw -B verify first)" >&2
    exit 5
  fi
done

OUT="$ROOT/target/schema-check"
rm -rf "$OUT"
mkdir -p "$OUT"
trap 'rm -rf "$OUT"' EXIT

# No Git Bash do Windows o Java precisa de caminho estilo Windows para jfr.file.
JOUT="$OUT"
if command -v cygpath >/dev/null 2>&1; then
  JOUT="$(cygpath -m "$OUT")"
fi
JAGENT="$AGENT_JAR"
JCLI="$CLI_JAR"
if command -v cygpath >/dev/null 2>&1; then
  JAGENT="$(cygpath -m "$AGENT_JAR")"
  JCLI="$(cygpath -m "$CLI_JAR")"
fi

"$JAVA" -javaagent:"$JAGENT=jfr.file=$JOUT/agent.jfr" -cp "$DEMO_JAR" demo.FixtureMain \
  > "$OUT/demo.out" 2> "$OUT/demo.err"
if [ ! -s "$OUT/agent.jfr" ]; then
  echo "FAIL: agent.jfr missing or empty" >&2
  cat "$OUT/demo.err" >&2
  exit 6
fi

"$JAVA" -jar "$JCLI" report "$JOUT/agent.jfr" --format json > "$OUT/report.json"
"$JAVA" -jar "$JCLI" report "$JOUT/agent.jfr" --requests --format json > "$OUT/report-requests.json"

"$PYTHON" - "$SCHEMA" "$OUT/report.json" "$OUT/report-requests.json" <<'PY'
import json
import sys

import jsonschema

schema = json.load(open(sys.argv[1], encoding="utf-8-sig"))
for path in sys.argv[2:]:
    data = json.load(open(path, encoding="utf-8-sig"))
    jsonschema.validate(data, schema)
    print("SCHEMA_VALID", path.rsplit("/", 1)[-1], "blockEvents=", data["summary"]["blockEvents"])
PY
