# native/graalvm.sh -- source this (do not exec).
#   Sets two bash arrays, NATIVE_IMAGE and JAVA_CMD, to a GraalVM 21 pair. The lookup order:
#     1. $GRAALVM_HOME/bin/{native-image,java}, then $JAVA_HOME/bin/... -- CI uses these after
#        graalvm/setup-graalvm@v1.
#     2. `native-image` on PATH alongside `java` -- a plain shell with GraalVM activated.
#     3. `mise exec java@oracle-graalvm-21.0.12 -- ...` -- the local developer setup.
#   None of them works: print one line explaining the choices and exit 1 (the caller must have
#   `set -e` so `|| exit 1` is not needed).

hexless_find_graalvm() {
  for base in "${GRAALVM_HOME:-}" "${JAVA_HOME:-}"; do
    if [ -n "$base" ] && [ -x "$base/bin/native-image" ] && [ -x "$base/bin/java" ]; then
      NATIVE_IMAGE=("$base/bin/native-image")
      JAVA_CMD=("$base/bin/java")
      return 0
    fi
  done
  if command -v native-image > /dev/null 2>&1 && command -v java > /dev/null 2>&1; then
    NATIVE_IMAGE=("$(command -v native-image)")
    JAVA_CMD=("$(command -v java)")
    return 0
  fi
  if command -v mise > /dev/null 2>&1; then
    NATIVE_IMAGE=(mise exec java@oracle-graalvm-21.0.12 -- native-image)
    JAVA_CMD=(mise exec java@oracle-graalvm-21.0.12 -- java)
    return 0
  fi
  echo "hexless: no GraalVM 21 found. Pick one:" >&2
  echo "  - point \$GRAALVM_HOME (or \$JAVA_HOME) at a GraalVM 21 install (bin/native-image, bin/java)" >&2
  echo "  - put GraalVM's native-image and java on \$PATH" >&2
  echo "  - install Oracle GraalVM 21 via mise (mise install java@oracle-graalvm-21.0.12)" >&2
  return 1
}

hexless_find_graalvm
