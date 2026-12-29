#!/usr/bin/env bash
#
# Hardwood's own build (regression-only): the time of a Maven build of one Hardwood commit,
# its tests included. See ./run-build.sh --help.
#
set -euo pipefail
cd "$(dirname "$0")"

# Part of the series' epoch, with nothing else: Hardwood's tests are what the series follows, so
# a change to them starts no new one.
BENCH_REGRESSION_PRESET='--warmup 1 --builds 3 -- verify -DsplitCoreTests'

usage() {
  cat <<EOF
Hardwood's own build, regression-only: times ./mvnw verify -DsplitCoreTests, the integration
tests included, on a checkout of the commit VERSION was built from. Every build starts without
build output, but with a filled Maven repository and import sorter cache.

Usage: HARDWOOD_CLONE=DIR ./run-build.sh --regression --hardwood-version VERSION
  --hardwood-version V  a release (built from its tag) or a snapshot named after its commit, as
                        nightly.sh names them (1.2.0-main4a0a5b0-SNAPSHOT)

HARDWOOD_CLONE is a clone of Hardwood that holds the commit; it is built in a worktree under
target/. The integration tests need a container runtime that Testcontainers finds.

Preset: $BENCH_REGRESSION_PRESET
One build that is not recorded, then three timed ones; in the quick profile one timed one, in the
smoke profile no unrecorded one either. Records per build the wall time, the CPU time and the
number of tests. The builds' logs are kept under target/build-time/logs.

While the builds run, the file \$NIGHTLY_BUILDING names, if set, exists: nightly.sh then lets
the integration tests' containers pass.
EOF
}

VERSION=""
REGRESSION=""
while (( $# )); do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    --regression) REGRESSION=1; shift ;;
    --hardwood-version) VERSION="${2:?--hardwood-version needs a value}"; shift 2 ;;
    *) echo "Unknown option: $1 (try --help)" >&2; exit 2 ;;
  esac
done
[ -n "$REGRESSION" ] || { echo "run-build.sh runs its preset only: pass --regression (try --help)" >&2; exit 2; }
[ -n "$VERSION" ] || { echo "Name a version with --hardwood-version (try --help)" >&2; exit 2; }
CLONE="${HARDWOOD_CLONE:-}"
[ -n "$CLONE" ] && git -C "$CLONE" rev-parse --git-dir > /dev/null 2>&1 \
  || { echo "Not recorded: HARDWOOD_CLONE names no clone of Hardwood ('$CLONE')"; exit 1; }

if git -C "$CLONE" rev-parse -q --verify "refs/tags/v$VERSION" > /dev/null; then
  REF="refs/tags/v$VERSION"
elif [[ "$VERSION" =~ -main([0-9a-f]{7,40})-SNAPSHOT$ ]]; then
  REF="${BASH_REMATCH[1]}"
else
  echo "Not recorded: $VERSION names no commit: it is neither a release tag nor <version>-main<commit>-SNAPSHOT"
  exit 1
fi
COMMIT="$(git -C "$CLONE" rev-parse -q --verify "$REF^{commit}")" \
  || { echo "Not recorded: no commit $REF in $CLONE"; exit 1; }

TREE="$PWD/target/build-time/hardwood"
if ! git -C "$TREE" rev-parse --git-dir > /dev/null 2>&1 \
    || [ "$(git -C "$TREE" rev-parse --show-toplevel)" != "$(realpath "$TREE")" ]; then
  rm -rf "$TREE"
  git -C "$CLONE" worktree prune
  git -C "$CLONE" worktree add -q --force --detach "$TREE" "$COMMIT"
fi
# A checkout killed half-way leaves a lock behind, on which every later one fails: start over.
if ! git -C "$TREE" checkout -q --force --detach "$COMMIT"; then
  rm -rf "$TREE"
  git -C "$CLONE" worktree prune
  git -C "$CLONE" worktree add -q --force --detach "$TREE" "$COMMIT"
fi
# Nothing of another commit's build stays: an older one fails on files it does not know. The
# build that is not recorded fills the caches again.
git -C "$TREE" clean -ffdxq
echo "Hardwood $VERSION at $(git -C "$TREE" log -1 --format='%h %s')"

counts="${BENCH_REGRESSION_PRESET%% -- *}"
[ "${BENCH_PROFILE:-}" != quick ] || counts='--warmup 1 --builds 1'
[ -z "${BENCH_SMOKE:-}" ] || counts='--warmup 0 --builds 1'
read -r -a args <<< "$counts -- ${BENCH_REGRESSION_PRESET#* -- }"
if [ -n "${NIGHTLY_BUILDING:-}" ]; then
  trap 'rm -f "$NIGHTLY_BUILDING"' EXIT
  touch "$NIGHTLY_BUILDING"
fi
python3 charts/buildtime.py --tree "$TREE" --version "$VERSION" --commit "$(git -C "$TREE" rev-parse --short=7 HEAD)" \
  --out target --logs "$PWD/target/build-time/logs/$VERSION" "${args[@]}"
