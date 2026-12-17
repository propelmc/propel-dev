#!/usr/bin/env bash
# Writes a release's module manifest and checksums next to its archives (release.yml):
#
#   scripts/module-manifest.sh DIR VERSION
#
# DIR holds propel-dev-VERSION-<target>.tar.gz (.zip on Windows) for the four release targets;
# this adds
#   DIR/module.json  what `propel install dev` and `propel update dev` read (`parse_module` in
#                    propelmc/propel's src/manifest.rs): the entry, `--doctor` support, the engine
#                    API it speaks, and each target's archive with its sha256
#   DIR/SHA256SUMS   `sha256sum` lines for the archives
# A missing archive, or a version that isn't plain semver (no leading `v`), fails.
set -euo pipefail

dir=${1:?usage: $0 DIR VERSION}
version=${2:?usage: $0 DIR VERSION}
if ! [[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ ]]; then
  echo "module-manifest: $version is not a release version (MAJOR.MINOR.PATCH[-PRE], no v)" >&2
  exit 2
fi
targets=(aarch64-apple-darwin aarch64-unknown-linux-gnu x86_64-pc-windows-msvc x86_64-unknown-linux-gnu)
# The engine API Propel Dev speaks, and the oldest engine with every feature it requires
# (`Features.REQUIRED`).
engine_api=1
engine_min=0.2.0

hash() {
  if command -v sha256sum > /dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

sums=
entries=
for t in "${targets[@]}"; do
  file=propel-dev-$version-$t.tar.gz
  entry=
  if [[ $t == *windows* ]]; then
    file=propel-dev-$version-$t.zip
    entry=', "entry": "bin/propel-dev.cmd"'
  fi
  if [ ! -f "$dir/$file" ]; then
    echo "module-manifest: $dir/$file is missing" >&2
    exit 1
  fi
  h=$(hash "$dir/$file")
  sums+="$h  $file"$'\n'
  entries+="${entries:+,}"$'\n'"    \"$t\": { \"file\": \"$file\", \"sha256\": \"$h\"$entry }"
done
printf '%s' "$sums" > "$dir/SHA256SUMS"
cat > "$dir/module.json" <<JSON
{
  "schema_version": 1,
  "name": "dev",
  "version": "$version",
  "summary": "Live development for Minecraft plugins",
  "entry": "bin/propel-dev",
  "doctor": true,
  "engine": { "api": $engine_api, "min": "$engine_min" },
  "targets": {$entries
  }
}
JSON
