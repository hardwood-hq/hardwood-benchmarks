#!/usr/bin/env bash
#
# Prints the path of a virtualenv under DIR with exactly the packages LOCK pins, creating it first
# where it is missing:
#
#   python/venv.sh LOCK DIR
#
# The locks are compiled under Python 3.14, so the virtualenv is too: python3 where that is 3.14,
# python3.14 otherwise, or $BENCH_PYTHON. Its name holds the lock's name and checksum and the
# interpreter's version, so a changed lock or interpreter makes a new one; it counts as built only
# once its install succeeded (a virtualenv cannot be renamed into place: its scripts name its
# path), and the lock's older virtualenvs for the same interpreter under DIR are removed then. Two
# builds of one virtualenv at the same time are not guarded against: the first time, run the
# scripts that need it one after another. Progress goes to stderr.
set -euo pipefail

lock="${1:?usage: python/venv.sh LOCK DIR}"
dir="${2:?usage: python/venv.sh LOCK DIR}"
py_version() { "$1" -c 'import sys; print("%d.%d" % sys.version_info[:2])' 2> /dev/null; }
py="${BENCH_PYTHON:-}"
if [[ -z "$py" ]]; then
  py=python3
  [[ "$(py_version python3)" == 3.14 ]] || py=python3.14
fi
version="$(py_version "$py")" || {
  echo "python/venv.sh: $lock is compiled under Python 3.14: install it as python3 or python3.14, or name an interpreter in \$BENCH_PYTHON" >&2
  exit 1
}
name="$(basename "$lock" .txt)"
venv="$dir/$name-$(cksum < "$lock" | cut -d' ' -f1)-py$version"
if [[ ! -f "$venv/.built" ]]; then
  mkdir -p "$dir"
  rm -rf "$venv"
  "$py" -m venv "$venv" >&2
  # --no-deps with pip check: the lock lists every package, and one it misses is an error rather
  # than a version pip picks. --only-binary: a package without a wheel for this interpreter is an
  # error rather than a build from source.
  "$venv/bin/pip" install -q --disable-pip-version-check --no-deps --only-binary :all: -r "$lock" >&2
  "$venv/bin/pip" check --disable-pip-version-check >&2
  touch "$venv/.built"
  for old in "$dir/$name"-*; do
    # Only this lock's, for this interpreter: requirements-* also matches requirements-otava-*.
    if [[ "$old" != "$venv" && "${old#"$dir/$name"-}" =~ ^[0-9]+-py"$version"$ ]]; then
      rm -rf "$old"
    fi
  done
fi
echo "$venv"
