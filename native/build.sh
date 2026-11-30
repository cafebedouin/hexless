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
cp="$(head -1 "$cpfile" | tr ':' '\n' | grep -v -E '/(scala-compiler|asm|asm-tree|asm-analysis)[^/]*\.jar$' | paste -sd: -)"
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

# The analysis step registers ~27 000 reflective methods (ast-fields.json + reflect-extra.json),
# which the default Serial GC with an auto-sized heap keeps thrashing on a memory-tight host
# (local LLM alongside, or the 14-16 GB GitHub runners). Pin the heap and, on Linux, swap in
# GC of the produced binary: serial by default (all GraalVM editions); HEXLESS_NATIVE_GC=G1 opts in on Oracle GraalVM.
# (The builder JVM's memory is set by -J-Xmx below; --gc does not affect the build.)
#   https://www.graalvm.org/jdk21/reference-manual/native-image/optimizations-and-performance/MemoryManagement/#g1-garbage-collector
# so on macOS we leave the collector default and only pin the heap.
#
# HEXLESS_BUILD_OS / HEXLESS_BUILD_MEM_BYTES / HEXLESS_BUILD_DRY_RUN override the uname and
# memory probes, and print the computed flags instead of invoking native-image. Tests and
# the round-2 report use that to verify what each GitHub runner would see.
os="${HEXLESS_BUILD_OS:-$(uname -s)}"

mem_bytes=""
case "$os" in
  Linux)
    mem_bytes="${HEXLESS_BUILD_MEM_BYTES:-$(($(awk '/^MemTotal:/ {print $2}' /proc/meminfo) * 1024))}"
    gc_opt="${HEXLESS_NATIVE_GC:+--gc=$HEXLESS_NATIVE_GC}"  # GraalVM Community supports only serial/epsilon; opt in on Oracle GraalVM
    ;;
  Darwin)
    mem_bytes="${HEXLESS_BUILD_MEM_BYTES:-$(sysctl -n hw.memsize 2>/dev/null || echo 0)}"
    gc_opt=""
    ;;
  *)
    mem_bytes="${HEXLESS_BUILD_MEM_BYTES:-0}"
    gc_opt=""
    ;;
esac

# Heap: 65% of total RAM, capped at 10 GiB, with a 2 GiB floor; below that we leave Xmx unset
# and let native-image pick (small hosts can't afford a fixed-size heap, and native-image's own
# auto sizing is better than a bad fixed value).
mem_mb=$(( mem_bytes / 1024 / 1024 ))
xmx_mb=$(( mem_mb * 65 / 100 ))
if [ "$xmx_mb" -gt 10240 ]; then xmx_mb=10240; fi
xmx_opt=""
if [ "$xmx_mb" -ge 2048 ]; then xmx_opt="-J-Xmx${xmx_mb}m"; fi

if [ -n "${HEXLESS_BUILD_DRY_RUN:-}" ]; then
  printf 'os=%s mem_mb=%s gc_opt=%q xmx_opt=%q\n' "$os" "$mem_mb" "$gc_opt" "$xmx_opt"
  exit 0
fi

exec "${NATIVE_IMAGE[@]}" \
  --no-fallback \
  ${gc_opt:+"$gc_opt"} \
  -H:+UnlockExperimentalVMOptions \
  ${xmx_opt:+"$xmx_opt"} \
  -J--add-opens=java.base/java.lang=ALL-UNNAMED \
  -J--add-opens=java.base/java.util=ALL-UNNAMED \
  --initialize-at-build-time=sigma,sigmastate,org.ergoplatform,scorex,scala,debox,org.bouncycastle,cats,io.circe,shapeless,fastparse,scodec \
  ${reflect_opt:+"$reflect_opt"} \
  -cp "$cp" \
  "$main" \
  "$out"
