#!/usr/bin/env bash
# native/smoke.sh <binary>
#   Runs every golden case under tests/cases against <binary> (a hexless executable, or bin/hexless) and
#   compares stdout, the exit code and (when the case has a `stderr` file) stderr with the recorded files. Prints `ok <name>` or `FAIL <name>` per case;
#   exits 1 if any case failed.
#
#   A case directory holds: args (one argument per line, $ROOT = the repository), stdout, exit, and
#   optionally stdin and `requires` (containing `map`: skipped when no map directory is found at
#   $HEXLESS_MAP or <repo>/jvm/target/map).
set -uo pipefail
if [ "$#" -ne 1 ]; then echo "usage: $0 <binary>" >&2; exit 2; fi
bin="$(readlink -f "$1")"
root="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"

have_map=0
if [ -n "${HEXLESS_MAP:-}" ] && [ -d "$HEXLESS_MAP" ]; then have_map=1; fi
if [ -d "$root/jvm/target/map" ]; then have_map=1; fi

tmp="$(mktemp)"
tmperr="$(mktemp)"
trap 'rm -f "$tmp" "$tmperr"' EXIT
fail=0
for dir in "$root"/tests/cases/*/; do
  name="$(basename "$dir")"
  req=""
  [ -f "$dir/requires" ] && req="$(tr -d '[:space:]' < "$dir/requires")"
  if [ -n "$req" ] && [ "$req" != "map" ]; then
    echo "FAIL $name (unknown requires '$req'; only 'map' is understood)"
    fail=1
    continue
  fi
  if [ "$req" = "map" ] && [ "$have_map" = 0 ]; then
    echo "skipped $name (needs the map)"
    continue
  fi
  args=()
  while IFS= read -r line || [ -n "$line" ]; do args+=("${line//\$ROOT/$root}"); done < "$dir/args"
  stdin=/dev/null
  [ -f "$dir/stdin" ] && stdin="$dir/stdin"
  "$bin" "${args[@]}" < "$stdin" > "$tmp" 2> "$tmperr"
  code=$?
  if [ "$code" = "$(tr -d '[:space:]' < "$dir/exit")" ] && cmp -s "$tmp" "$dir/stdout" \
     && { [ ! -f "$dir/stderr" ] || cmp -s "$tmperr" "$dir/stderr"; }; then
    echo "ok $name"
  else
    echo "FAIL $name"
    fail=1
  fi
done
exit "$fail"
