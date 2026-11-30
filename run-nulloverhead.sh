#!/usr/bin/env bash
# Throwaway probe: per-value cost of nullability and repetition. Not for the suite.
set -euo pipefail
cd "$(dirname "$0")"
source ./bench-common.sh
BENCH_PACKAGE='probe'
BENCH_REGRESSION_PRESET=''
BENCH_REGRESSION_INCLUDE='read'
BENCH_FLAGS='--threads perf.threads'
BENCH_USAGE="Throwaway null-overhead probe.
$BENCH_COMMON_USAGE"
bench_parse_args "$@"
bench_build
bench_run dev.hardwood.benchmarks.probe.NullOverheadProbe
bench_epilogue
