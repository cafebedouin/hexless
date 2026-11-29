#!/usr/bin/env bash
# native/build.sh <main-class> <output-path>
#   Builds a native image for <main-class> at <output-path>, using the classpath hexless already writes
#   to jvm/target/hexless-classpath.txt (first line), minus scala-compiler and asm* jars (the ToolBox and
#   bytecode map are not called from native images), plus jvm/target/scala-2.12/classes.
#
#   Needs GraalVM 21 on the mise runtime list: install with `mise install java@oracle-graalvm-21.0.12`.
set -euo pipefail
if [ "$#" -ne 2 ]; then echo "usage: $0 <main-class> <output-path>" >&2; exit 2; fi
main="$1"
out="$2"

root="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
jvm="$root/jvm"
cpfile="$jvm/target/hexless-classpath.txt"

if [ ! -f "$cpfile" ]; then
  echo "$0: $cpfile missing; run bin/hexless once to build it" >&2
  exit 1
fi

# Trim scala-compiler and asm* jars from the classpath, then append the compiled classes.
cp="$(head -1 "$cpfile" | tr ':' '\n' | grep -v -E '/(scala-compiler|asm|asm-tree|asm-analysis)[^/]*\.jar$' | paste -sd:)"
cp="$cp:$jvm/target/scala-2.12/classes"

mkdir -p "$(dirname "$out")"

exec mise exec java@oracle-graalvm-21.0.12 -- native-image \
  --no-fallback \
  -H:+UnlockExperimentalVMOptions \
  -J--add-opens=java.base/java.lang=ALL-UNNAMED \
  -J--add-opens=java.base/java.util=ALL-UNNAMED \
  --initialize-at-build-time=sigma,sigmastate,org.ergoplatform,scorex,scala,debox,org.bouncycastle \
  -H:ReflectionConfigurationFiles="$root/native/reflect-extra.json" \
  -cp "$cp" \
  "$main" \
  "$out"
