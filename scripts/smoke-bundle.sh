#!/usr/bin/env bash
# Runs a release archive (cli/build/dist/propel-dev-*.tar.gz) the way a user without Java would:
# no JAVA_HOME, and a PATH of a few POSIX tools and no `java`. It has to print its version,
# answer `--doctor --json` from its bundled runtime, scaffold a project with `new`, and start a
# session of it in the background, which gets no further than a Propel that isn't there.
#
#   scripts/smoke-bundle.sh ARCHIVE [VERSION]
#
# Windows' .zip is smoked by smoke-bundle.ps1, through bin/propel-dev.cmd. The archive is unpacked
# into a directory with a space in its name, as a user's home may have.
set -euo pipefail

archive=${1:?usage: $0 ARCHIVE [VERSION]}
version=${2:-}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

install="$work/propel dev"
mkdir -p "$install" "$work/tools" "$work/home" "$work/projects"
tar -xzf "$archive" -C "$install"
for tool in sh dirname readlink chmod uname cat ls; do
  ln -s "$(command -v "$tool")" "$work/tools/$tool"
done
# A link onto the PATH, as a user would make one, must lead to the archive's own bin/.
ln -s "$install/bin/propel-dev" "$work/tools/propel-dev"

# Java has the user's home from the system, whatever HOME says; a Mac's has it from CFFIXED_USER_HOME.
# JNA unpacks its library below that, or on Linux into XDG_CACHE_HOME.
run() {
  env -i HOME="$work/home" CFFIXED_USER_HOME="$work/home" XDG_CACHE_HOME="$work/caches" \
    PROPEL_HOME="$work/propel-home" PATH="$work/tools" TERM=dumb LANG=C.UTF-8 "$@"
}

if run sh -c 'command -v java' > /dev/null; then
  echo "smoke: java is on the stripped PATH" >&2
  exit 1
fi

out=$(run propel-dev --version)
echo "$out"
case $out in
  "propel-dev ${version:-}"*) ;;
  *) echo "smoke: --version said '$out'" >&2; exit 1 ;;
esac

# jq runs outside the stripped environment, on what the archive printed.
check() { # ID STATUS [SUMMARY-PREFIX]: the --doctor --json row ID says so
  jq -e --arg id "$1" --arg status "$2" --arg prefix "${3:-}" \
    '.checks[] | select(.id == $id) | .status == $status and (.summary | startswith($prefix))' \
    <<< "$doctor" > /dev/null
}
doctor=$(cd "$work/projects" && run propel-dev --doctor --json)
echo "$doctor"
check dev.java pass "bundled Java " || { echo "smoke: --doctor --json did not find the bundled runtime" >&2; exit 1; }
check dev.jars pass || { echo "smoke: the embedded jars are broken" >&2; exit 1; }

run propel-dev --help | grep -q "Usage: propel dev"

(cd "$work/projects" && run propel-dev new smoke --author Smoke < /dev/null)
test -f "$work/projects/smoke/propel.toml"
doctor=$(cd "$work/projects/smoke" && run propel-dev --doctor --json)
check dev.recipe pass || { echo "smoke: the new project's recipe is not valid: $doctor" >&2; exit 1; }

status=0
said=$(cd "$work/projects/smoke" &&
  run PROPEL_HOST=http://127.0.0.1:9 PROPEL_API_TOKEN=smoke propel-dev --detach --eula --json 2>&1) || status=$?
echo "$said"
if [ $status != 13 ] || [ "$(jq -r .error.code <<< "$said")" != daemon_unreachable ]; then
  echo "smoke: --detach ended with $status" >&2
  exit 1
fi
test -d "$work/propel-home/dev-cache" || { echo "smoke: the session kept its cache elsewhere" >&2; exit 1; }
echo "smoke: $archive runs without Java"
