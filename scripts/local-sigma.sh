#!/usr/bin/env bash
# scripts/local-sigma.sh <checkout>
#   Publishes the sigma-state <checkout> into ~/.ivy2/local under a distinct version
#   <upstream>-local-<short sha> (so it never shadows the Maven artifact in later builds),
#   and prints that version on stdout.
#
#   The upstream version is the nearest git tag, stripped of a leading `v`; if no tag is
#   reachable we fall back to 0.0.0. The sbt call is `set ThisBuild / version := "<v>"`
#   followed by `sigma/publishLocal`, as the task-12 controller ruling requires.
#
#   Called by bin/hexless and bin/hexless-scala when HEXLESS_SIGMA_SRC is set, and by the
#   release workflow for the map build. Build output (sbt chatter) goes to stderr; only
#   the published version is printed to stdout, so callers can capture it with $(...).
set -euo pipefail
if [ "$#" -ne 1 ]; then echo "usage: $0 <checkout>" >&2; exit 2; fi
checkout="$(cd "$1" 2>/dev/null && pwd)" || { echo "$0: $1 is not a directory" >&2; exit 1; }
[ -f "$checkout/build.sbt" ] || { echo "$0: $checkout/build.sbt not found; is this sigma-state?" >&2; exit 1; }
grep -q 'name := "sigma-state"' "$checkout/build.sbt" \
  || { echo "$0: $checkout does not look like a sigma-state checkout (no 'name := \"sigma-state\"' in build.sbt)" >&2; exit 1; }

cd "$checkout"
sha="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
upstream="$(git describe --tags --abbrev=0 2>/dev/null | sed 's/^v//')"
[ -n "$upstream" ] || upstream="0.0.0"
version="${upstream}-local-${sha}"

# The `sigma` root project publishes org.scorexfoundation:sigma-state_2.N with the
# aggregated sources of all crossProject subprojects (see rootSettings in the upstream
# build.sbt). Its default scalaVersion is 2.13, but hexless depends on the 2.12 artifact,
# so we flip the build to Scala 2.12 (`++2.12.21`) before publishLocal. Its pom lists flat
# external dependencies (debox, scorex-util, ...) at the matching Scala binary version.
echo "$0: publishing sigma-state $version from $checkout to ~/.ivy2/local (Scala 2.12)" >&2
sbt --batch "set ThisBuild / version := \"$version\"" ++2.12.21 sigma/publishLocal >&2

printf '%s\n' "$version"
