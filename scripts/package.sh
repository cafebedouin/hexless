#!/usr/bin/env bash
# scripts/package.sh <os>-<arch> [<version>]
#   Writes native/out/hexless-<version>-<os>-<arch>.tar.gz. The tarball holds:
#     bin/hexless                    -- the native binary at native/out/hexless
#     share/hexless/map/*.tsv        -- the reader-flow map at jvm/target/map
#   so that an unpacked tarball lets `bin/hexless map ...` find its data at ../share/hexless/map
#   (MapCmd.findMapDir detects the binary's own directory and walks the share/ path).
#
#   <version> is the release's hexless version. If omitted, we read $HEXLESS_VERSION, else parse
#   `git describe --tags --match 'v*'` (dropping the leading `v`). The release workflow passes it
#   in explicitly; a local invocation picks whatever the tree is at.
set -euo pipefail

if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
  echo "usage: $0 <os>-<arch> [<version>]" >&2
  exit 2
fi
oa="$1"
case "$oa" in
  linux-x86_64|linux-arm64|macos-arm64|macos-x86_64) ;;
  *) echo "$0: expected <os>-<arch> like linux-x86_64, linux-arm64 or macos-arm64; got '$oa'" >&2; exit 2 ;;
esac

root="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
bin="$root/native/out/hexless"
map="$root/jvm/target/map"
[ -x "$bin" ] || { echo "$0: $bin missing or not executable; run native/build.sh first" >&2; exit 1; }
[ -d "$map" ] || { echo "$0: $map missing; run bin/hexless-map-build first" >&2; exit 1; }

if [ "$#" -eq 2 ]; then
  version="$2"
elif [ -n "${HEXLESS_VERSION:-}" ]; then
  version="$HEXLESS_VERSION"
else
  version="$(cd "$root" && git describe --tags --match 'v*' --dirty 2>/dev/null | sed 's/^v//')"
  [ -n "$version" ] || { echo "$0: could not determine the hexless version (pass it as the second argument or set HEXLESS_VERSION)" >&2; exit 2; }
fi

stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
pkgdir="$stage/hexless-$version-$oa"
mkdir -p "$pkgdir/bin" "$pkgdir/share/hexless/map"
install -m 0755 "$bin" "$pkgdir/bin/hexless"
# Install each TSV preserving its name.
for tsv in "$map"/*.tsv; do
  install -m 0644 "$tsv" "$pkgdir/share/hexless/map/"
done

out="$root/native/out/hexless-$version-$oa.tar.gz"
mkdir -p "$(dirname "$out")"
tar -C "$stage" -czf "$out" "hexless-$version-$oa"
echo "$0: wrote $out"
