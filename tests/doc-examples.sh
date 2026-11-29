#!/usr/bin/env bash
# tests/doc-examples.sh
#   Runs every line that begins with `$ hexless` inside README.md and skills/hexless/SKILL.md, against
#   bin/hexless (the `$ ` removed; lines for hexless-scala or other tools are not run). Each line must exit
#   0. A line that is meant to fail ends with a comment naming its exit code:
#       $ hexless compile 'sigmaProp(HEIGHT >'   # exit 1
#   Output is not compared: the golden cases (tests/cases) check that. Each line runs alone, in bash, with
#   bin/ first on PATH, so `hexless`, `$(hexless ...)` and pipes into `hexless` all work. Exit 1 if any
#   line exits differently from what it says. Needs what bin/hexless needs (and map data for `hexless map`).
set -u
root="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
export PATH="$root/bin:$PATH"
cd "$root"
fail=0; n=0
for f in README.md skills/hexless/SKILL.md; do
  while IFS= read -r line; do
    cmd="${line#\$ }"
    want=0
    if [[ "$cmd" =~ [[:space:]]\#[[:space:]]exit[[:space:]]([0-9]+)[[:space:]]*$ ]]; then want="${BASH_REMATCH[1]}"; fi
    n=$((n+1))
    bash -c "$cmd" >/dev/null 2>&1 </dev/null
    got=$?
    if [ "$got" -ne "$want" ]; then
      echo "FAIL ($f): exit $got, expected $want: $cmd" >&2
      fail=1
    fi
  done < <(grep -E '^\$ hexless( |$)' "$f")
done
echo "doc-examples: $n example(s), $([ $fail -eq 0 ] && echo all as stated || echo FAILURES)"
exit $fail
