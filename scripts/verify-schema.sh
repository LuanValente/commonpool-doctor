#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -lt 3 ]; then
  echo "usage: $0 <javap> <original-java-class> <transformed-class-file>" >&2
  exit 2
fi

JAVAP="$1"
ORIGINAL="$2"
TRANSFORMED="$3"

if [ ! -f "$TRANSFORMED" ]; then
  echo "FAIL: transformed class not found: $TRANSFORMED" >&2
  exit 3
fi

TMPDIR="$(mktemp -d)"
trap 'rm -rf "$TMPDIR"' EXIT

"$JAVAP" -p "$ORIGINAL" > "$TMPDIR/orig.txt"
"$JAVAP" -p "$TRANSFORMED" > "$TMPDIR/trans.txt"

members() {
  sed 's/\r$//' "$1" \
    | grep -E ';\s*$' \
    | sed 's/^[[:space:]]*//; s/[[:space:]]*$//' \
    | LC_ALL=C sort
}

members "$TMPDIR/orig.txt" > "$TMPDIR/orig.members"
members "$TMPDIR/trans.txt" > "$TMPDIR/trans.members"

LC_ALL=C comm -23 "$TMPDIR/orig.members" "$TMPDIR/trans.members" > "$TMPDIR/removed.txt"
LC_ALL=C comm -13 "$TMPDIR/orig.members" "$TMPDIR/trans.members" > "$TMPDIR/added.txt"

removed_count="$(wc -l < "$TMPDIR/removed.txt" | tr -d ' ')"
added_count="$(wc -l < "$TMPDIR/added.txt" | tr -d ' ')"

status=0
if [ "$removed_count" -ne 0 ]; then
  echo "FAIL: membros removidos/alterados ($removed_count):" >&2
  cat "$TMPDIR/removed.txt" >&2
  status=1
fi

if [ "$added_count" -ne 1 ]; then
  echo "FAIL: esperado exatamente 1 membro novo, encontrado $added_count:" >&2
  cat "$TMPDIR/added.txt" >&2
  status=1
else
  added_line="$(cat "$TMPDIR/added.txt")"
  if echo "$added_line" | grep -q '('; then
    echo "FAIL: membro novo parece metodo, nao campo: $added_line" >&2
    status=1
  fi
  if ! echo "$added_line" | grep -Eq '^private transient (synthetic )?java\.lang\.Object \$cpd\$ctx;$'; then
    echo "FAIL: campo novo inesperado: $added_line" >&2
    status=1
  fi
fi

# Confirma os flags ACC_PRIVATE | ACC_TRANSIENT | ACC_SYNTHETIC no javap -v.
flags="$("$JAVAP" -p -v "$TRANSFORMED" 2>/dev/null | sed 's/\r$//' | awk '
  /\$cpd\$ctx;$/ && /private/ { found=1; n=0; next }
  found && n < 4 { print; n++ }
')"
if ! echo "$flags" | grep -q 'ACC_SYNTHETIC'; then
  echo "FAIL: campo \$cpd\$ctx sem flag ACC_SYNTHETIC (javap -v):" >&2
  echo "$flags" >&2
  status=1
fi
if ! echo "$flags" | grep -q 'ACC_TRANSIENT'; then
  echo "FAIL: campo \$cpd\$ctx sem flag ACC_TRANSIENT (javap -v):" >&2
  echo "$flags" >&2
  status=1
fi

if [ "$status" -ne 0 ]; then
  exit 1
fi

echo "SCHEMA OK: 0 membros removidos, 1 campo novo, 0 metodos novos"
echo "campo novo: $(cat "$TMPDIR/added.txt")"
echo "flags: $(echo "$flags" | grep 'flags:' | head -1 | sed 's/^[[:space:]]*//')"
