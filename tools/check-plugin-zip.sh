#!/usr/bin/env bash
# Checks the plugin zip before release: both helpers are inside, each equals
# the helper the build was given, and each one's SHA-256 equals the value
# compiled into the plugin (HelperHashes), read back from the class file.
#
#   tools/check-plugin-zip.sh <folder with the zip> <helpers folder>
set -euo pipefail

dist=$1
given=$2
zips=("$dist"/*.zip)
[ "${#zips[@]}" -eq 1 ] && [ -f "${zips[0]}" ] || { echo "expected one zip in $dist" >&2; exit 1; }
zip=${zips[0]}

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
unzip -q "$zip" -d "$work/zip"
jars=("$work"/zip/*/lib/gpu-monitor-*.jar)
[ "${#jars[@]}" -eq 1 ] && [ -f "${jars[0]}" ] || { echo "plugin jar not found in $zip" >&2; exit 1; }
jar=${jars[0]}
unzip -q "$jar" -d "$work/jar"

lic=("$work"/zip/*/LICENSE)
[ -f "${lic[0]}" ] || { echo "LICENSE missing from the zip" >&2; exit 1; }
[ -f "$work/jar/META-INF/LICENSE" ] || { echo "META-INF/LICENSE missing from the plugin jar" >&2; exit 1; }

# The compiled-in values, as javap prints the constants.
consts=$(javap -constants -cp "$jar" com.nubaid.gpumonitor.HelperHashes)
for rid in win-x64 win-arm64; do
  name=$(echo "$rid" | tr 'a-z-' 'A-Z_')
  inside="$work/jar/helpers/$rid/gpumon.exe"
  [ -f "$inside" ] || { echo "helpers/$rid/gpumon.exe missing from the plugin jar" >&2; exit 1; }
  sha=$(sha256sum "$inside" | cut -d' ' -f1)
  want=$(sha256sum "$given/$rid/gpumon.exe" | cut -d' ' -f1)
  compiled=$(echo "$consts" | sed -n "s/.* $name = \"\([0-9a-f]*\)\";.*/\1/p")
  [ "$sha" = "$want" ] || { echo "$rid: bundled $sha, given $want" >&2; exit 1; }
  [ "$sha" = "$compiled" ] || { echo "$rid: bundled $sha, compiled in '$compiled'" >&2; exit 1; }
  echo "$rid: gpumon.exe $sha (bundled, given and compiled in)"
done
echo "OK: $(basename "$zip")"
