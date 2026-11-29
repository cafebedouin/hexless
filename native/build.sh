#!/usr/bin/env bash
# native/build.sh
#   Builds the native-image binary at native/out/hexless from sigma.hexless.Main, using the
#   classpath hexless already writes to jvm/target/hexless-classpath.txt (first line), minus
#   scala-compiler and asm* jars (the ToolBox lives in sigma.hexless.Build / ScalaMain, which
#   Main does not reach; the bytecode map lives in sigma.hexless.map.MapBuild, which Main does
#   not reach either; neither can run in a native image).
#
#   Reads the config captured by native/trace.sh (under jvm/src/main/resources/META-INF/native-image/
#   io.github.mwaddip/hexless/) and two reflection hint files:
#     native/ast-fields.json   -- every sigma/ast/*.class with allDeclaredFields+allDeclaredConstructors,
#                                 so Pretty.paramNames and Kiama's MakeDuper work on every AST node.
#     native/reflect-extra.json -- a broader historical safety net (sigma.compiler, sigma.kiama,
#                                 sigma.data, top-level sigma.* traits). See the feasibility notes.
#
#   GraalVM 21 lookup goes through native/graalvm.sh: $GRAALVM_HOME, then $JAVA_HOME, then
#   a native-image on PATH (CI after graalvm/setup-graalvm@v1), else mise exec of Oracle
#   GraalVM 21 (local dev). The script exits with a clear message when none is available.
set -euo pipefail

root="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
jvm="$root/jvm"
cpfile="$jvm/target/hexless-classpath.txt"
main="sigma.hexless.Main"
out="$root/native/out/hexless"

# shellcheck source=graalvm.sh
. "$root/native/graalvm.sh"

if [ ! -f "$cpfile" ]; then
  echo "$0: $cpfile missing; run bin/hexless once to build it" >&2
  exit 1
fi

# Trim scala-compiler and asm* jars from the classpath, then append the compiled classes.
cp="$(head -1 "$cpfile" | tr ':' '\n' | grep -v -E '/(scala-compiler|asm|asm-tree|asm-analysis)[^/]*\.jar$' | paste -sd:)"
cp="$cp:$jvm/target/scala-2.12/classes"

# Reflection config: ast-fields.json plus the historical reflect-extra.json. Both files are
# accepted whether they exist or not; the agent config under META-INF is the baseline.
reflect=()
for f in "$root/native/ast-fields.json" "$root/native/reflect-extra.json"; do
  [ -f "$f" ] && reflect+=("$f")
done
reflect_opt=""
if [ "${#reflect[@]}" -gt 0 ]; then
  reflect_opt="-H:ReflectionConfigurationFiles=$(IFS=,; echo "${reflect[*]}")"
fi

mkdir -p "$(dirname "$out")"

# -J-Xmx8g + --gc=G1: the analysis step registers ~27k reflective methods (ast-fields.json
# + reflect-extra.json), which the default Serial GC with an auto-sized heap keeps thrashing
# on a host with little free memory (e.g. a local LLM running alongside, or the 14-16 GB
# GitHub runners). 8 GB and G1 keep the build deterministic across the local box and CI.
exec "${NATIVE_IMAGE[@]}" \
  --no-fallback \
  --gc=G1 \
  -H:+UnlockExperimentalVMOptions \
  -J-Xmx8g \
  -J--add-opens=java.base/java.lang=ALL-UNNAMED \
  -J--add-opens=java.base/java.util=ALL-UNNAMED \
  --initialize-at-build-time=sigma,sigmastate,org.ergoplatform,scorex,scala,debox,org.bouncycastle,cats,io.circe,shapeless,fastparse,scodec \
  ${reflect_opt:+"$reflect_opt"} \
  -cp "$cp" \
  "$main" \
  "$out"
