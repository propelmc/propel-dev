#!/usr/bin/env bash
# Prints the version that the build gives Propel Dev (`version` in buildSrc's
# propel-dev.java.gradle.kts), which the release's tag and archives carry. Fails when there is none.
set -euo pipefail
cd "$(dirname "$0")/.."
v=$(sed -n 's/^version = "\(.*\)"$/\1/p' buildSrc/src/main/kotlin/propel-dev.java.gradle.kts)
if [ -z "$v" ]; then
  echo "version: buildSrc/src/main/kotlin/propel-dev.java.gradle.kts says no version" >&2
  exit 1
fi
echo "$v"
