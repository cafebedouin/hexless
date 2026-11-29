#!/usr/bin/env bash
# native/trace.sh
#   Runs sigma.hexless.Main on GraalVM 21 with the native-image agent once per golden case
#   under tests/cases/, merging the captured reflection / resource / proxy configs into
#   jvm/src/main/resources/META-INF/native-image/io.github.mwaddip/hexless/. This covers every
#   path native/build.sh will reach at run time: eval's lenient deserialization, tx JSON through
#   circe + JsonCodecs, the compiler, `map`, and so on.
#
#   Each case directory holds args (one per line, $ROOT = the repository root) and optionally
#   stdin; the trace runs with the same substitution and the same stdin so every byte the Main
#   command would read during a real run is also read during the trace.
#
#   Full classpath (no trimming): the trace must observe every path the JVM might walk, even
#   paths that the native image itself will not include.
#
#   The script starts from a clean slate: it wipes the merged config directory first so a
#   previous trace does not leave stale entries.
#
#   GraalVM 21 lookup goes through native/graalvm.sh: $GRAALVM_HOME, then $JAVA_HOME, then
#   a java on PATH (CI after graalvm/setup-graalvm@v1), else mise exec of Oracle GraalVM 21
#   (local dev).
set -euo pipefail
root="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
jvm="$root/jvm"
cpfile="$jvm/target/hexless-classpath.txt"
main="sigma.hexless.Main"

if [ ! -f "$cpfile" ]; then
  echo "$0: $cpfile missing; run bin/hexless once to build it" >&2
  exit 1
fi

# shellcheck source=graalvm.sh
. "$root/native/graalvm.sh"

cp="$(head -1 "$cpfile"):$jvm/target/scala-2.12/classes"
cfgdir="$jvm/src/main/resources/META-INF/native-image/io.github.mwaddip/hexless"
# The map is required by `map` cases; require it here too, so those traces actually exercise
# the map readers. HEXLESS_MAP overrides the default location (jvm/target/map).
map="${HEXLESS_MAP:-$jvm/target/map}"
if [ ! -d "$map" ]; then
  echo "$0: no map directory at $map (set HEXLESS_MAP or run bin/hexless-map-build)" >&2
  exit 1
fi
export HEXLESS_MAP="$map"

# Start from a clean merged config so a previous trace does not keep stale entries.
rm -rf "$cfgdir"
mkdir -p "$cfgdir"

cases_dir="$root/tests/cases"
[ -d "$cases_dir" ] || { echo "$0: no $cases_dir" >&2; exit 1; }
total=0
for dir in "$cases_dir"/*/; do
  name="$(basename "$dir")"
  req=""
  [ -f "$dir/requires" ] && req="$(tr -d '[:space:]' < "$dir/requires")"
  if [ -n "$req" ] && [ "$req" != "map" ]; then
    echo "$0: case $name: unknown requires '$req'" >&2
    exit 1
  fi
  # Read args with $ROOT substitution.
  args=()
  while IFS= read -r line || [ -n "$line" ]; do args+=("${line//\$ROOT/$root}"); done < "$dir/args"
  stdin=/dev/null
  [ -f "$dir/stdin" ] && stdin="$dir/stdin"
  echo ">> trace $name (${#args[@]} argument(s)$([ "$stdin" != "/dev/null" ] && echo ", with stdin"))"
  # The command may exit non-zero on purpose (golden cases include usage errors, truncation,
  # missing files). The trace captures reflection either way; we never want a bad-input case to
  # abort the batch. Redirect stdout/stderr so a run's output does not drown the progress log.
  "${JAVA_CMD[@]}" \
    --add-opens java.base/java.lang=ALL-UNNAMED \
    --add-opens java.base/java.util=ALL-UNNAMED \
    "-agentlib:native-image-agent=config-merge-dir=$cfgdir" \
    -cp "$cp" "$main" "${args[@]}" < "$stdin" > /dev/null 2>&1 || true
  total=$((total + 1))
done

echo "$0: traced $total case(s); merged config at $cfgdir"
