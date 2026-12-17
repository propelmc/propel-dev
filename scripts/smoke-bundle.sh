#!/usr/bin/env bash
# Runs a release archive (cli/build/dist/propel-dev-*.tar.gz) the way a user without Java would:
# no JAVA_HOME, and a PATH of a few POSIX tools and no `java`. It has to print its version,
# answer `--doctor --json` from its bundled runtime, and scaffold a project with `new`.
#
#   scripts/smoke-bundle.sh ARCHIVE [VERSION]
#
# Windows' .zip is smoked by ci.yml itself, through bin/propel-dev.cmd.
set -euo pipefail

archive=${1:?usage: $0 ARCHIVE [VERSION]}
version=${2:-}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

mkdir -p "$work/install" "$work/tools" "$work/home" "$work/projects"
tar -xzf "$archive" -C "$work/install"
for tool in sh dirname readlink chmod uname cat ls; do
  ln -s "$(command -v "$tool")" "$work/tools/$tool"
done
# A link onto the PATH, as a user would make one, must lead to the archive's own bin/.
ln -s "$work/install/bin/propel-dev" "$work/tools/propel-dev"

run() {
  env -i HOME="$work/home" PATH="$work/tools" TERM=dumb LANG=C.UTF-8 "$@"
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

doctor=$(cd "$work/projects" && run propel-dev --doctor --json)
echo "$doctor"
case $doctor in
  *'"id":"java","title":"Java runtime","status":"pass","summary":"bundled Java '*) ;;
  *) echo "smoke: --doctor --json did not find the bundled runtime" >&2; exit 1 ;;
esac
case $doctor in
  *'"id":"jars","title":"Companion and agent","status":"pass"'*) ;;
  *) echo "smoke: the embedded jars are broken" >&2; exit 1 ;;
esac

run propel-dev --help | grep -q "Usage: propel dev"

(cd "$work/projects" && run propel-dev new smoke --author Smoke < /dev/null)
test -f "$work/projects/smoke/propel.toml"
recipe=$(cd "$work/projects/smoke" && run propel-dev --doctor --json)
case $recipe in
  *'"id":"recipe","title":"propel.toml","status":"pass"'*) ;;
  *) echo "smoke: the new project's recipe is not valid: $recipe" >&2; exit 1 ;;
esac
echo "smoke: $archive runs without Java"
