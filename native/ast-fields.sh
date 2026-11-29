#!/usr/bin/env bash
# native/ast-fields.sh
#   Extracts every sigma/ast/*.class from the sigma-state jar (its path read from
#   jvm/target/hexless-classpath.txt) and writes a GraalVM reflection config at
#   native/ast-fields.json: one entry per class with "allDeclaredFields": true, so
#   Pretty.paramNames (jvm/src/main/scala/sigma/hexless/Pretty.scala) can read case-class
#   field names on every AST node at run time -- not only on the AST classes whose fields
#   the trace agent happened to observe in some golden case.
#
#   The script is static: it walks the jar's directory of .class entries under sigma/ast/,
#   not a JVM. native/build.sh includes this file in -H:ReflectionConfigurationFiles so the
#   image carries the metadata.
set -euo pipefail
root="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
jvm="$root/jvm"
cpfile="$jvm/target/hexless-classpath.txt"
out="$root/native/ast-fields.json"

if [ ! -f "$cpfile" ]; then
  echo "$0: $cpfile missing; run bin/hexless once to build it" >&2
  exit 1
fi

sigma="$(head -1 "$cpfile" | tr ':' '\n' | grep -E '/sigma-state_2\.12-[0-9].*\.jar$' | head -1)"
[ -n "$sigma" ] || { echo "$0: sigma-state jar not found on the classpath" >&2; exit 1; }
[ -f "$sigma" ] || { echo "$0: sigma-state jar $sigma does not exist" >&2; exit 1; }

# Classes under sigma/ast/ at the jar's top level (one slash, no deeper sub-packages: the
# AST lives directly in sigma.ast; sigma.ast.syntax etc. hold helpers that are not AST
# nodes). `unzip -Z1` prints one entry per line without the size/date noise `unzip -l` has.
tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT
unzip -Z1 "$sigma" 'sigma/ast/*.class' > "$tmp"
# Filter out nested sub-packages (any further slashes after sigma/ast/).
grep -E '^sigma/ast/[^/]+\.class$' "$tmp" > "$tmp.flat"
count="$(wc -l < "$tmp.flat")"
[ "$count" -gt 0 ] || { echo "$0: no sigma/ast/ classes found in $sigma" >&2; exit 1; }

# sigma/ast/Foo.class -> sigma.ast.Foo; nested classes (sigma/ast/Foo$Bar.class) keep their $.
awk -F'/' '{
  cls = $0
  sub(/\.class$/, "", cls)
  gsub(/\//, ".", cls)
  if (NR > 1) printf(",\n")
  printf("  { \"name\": \"%s\", \"allDeclaredFields\": true, \"allDeclaredConstructors\": true }", cls)
}' "$tmp.flat" > "$tmp.json"

{
  echo "["
  cat "$tmp.json"
  echo
  echo "]"
} > "$out"

echo "$0: wrote $count entries to $out" >&2
