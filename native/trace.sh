#!/usr/bin/env bash
# native/trace.sh <main-class> <args-file>...
#   Runs <main-class> on GraalVM 21 with the native-image agent once per <args-file>, merging the
#   captured reflection / resource / proxy configs into
#   jvm/src/main/resources/META-INF/native-image/io.github.mwaddip/hexless/.
#
#   Each args-file holds one argument per line (an empty file means no arguments).
#   Full classpath (no trimming): the trace must observe every path the JVM might walk.
set -euo pipefail
if [ "$#" -lt 2 ]; then echo "usage: $0 <main-class> <args-file>..." >&2; exit 2; fi
main="$1"; shift

root="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
jvm="$root/jvm"
cpfile="$jvm/target/hexless-classpath.txt"

if [ ! -f "$cpfile" ]; then
  echo "$0: $cpfile missing; run bin/hexless once to build it" >&2
  exit 1
fi

cp="$(head -1 "$cpfile"):$jvm/target/scala-2.12/classes"
cfgdir="$jvm/src/main/resources/META-INF/native-image/io.github.mwaddip/hexless"
mkdir -p "$cfgdir"

for args_file in "$@"; do
  if [ ! -f "$args_file" ]; then
    echo "$0: args file $args_file not found" >&2
    exit 1
  fi
  mapfile -t args < "$args_file"
  echo ">> tracing $main with args from $args_file (${#args[@]} argument(s))"
  mise exec java@oracle-graalvm-21.0.12 -- java \
    --add-opens java.base/java.lang=ALL-UNNAMED \
    --add-opens java.base/java.util=ALL-UNNAMED \
    "-agentlib:native-image-agent=config-merge-dir=$cfgdir" \
    -cp "$cp" "$main" "${args[@]}"
done
