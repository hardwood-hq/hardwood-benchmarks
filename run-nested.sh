#!/usr/bin/env bash
#
# Nested read benchmark: deeply nested struct/list/map records from an Overture
# Maps places file. Contenders: Hardwood's typed row reader and column readers vs
# AvroParquetReader. See ./run-nested.sh --help.
#
set -euo pipefail
cd "$(dirname "$0")"
source ./bench-common.sh

BENCH_PACKAGE='nested'
BENCH_REGRESSION_PRESET='--rows 100000 --warmup 18'
BENCH_REGRESSION_INCLUDE='hardwoodRowReader(Typed|Generic)'
BENCH_FLAGS='--file perf.file
--rows perf.rows'
BENCH_USAGE="Nested read benchmark (Overture Maps places, full record reconstruction).

Usage: ./run-nested.sh [options]
  --file PATH       nested parquet file
  --rows N          stop each scan after N rows (default 0 = the whole file). A
                    capped run reads the leading row groups, so it is a cheaper
                    stand-in for the corpus rather than a smaller version of it;
                    every contender and the gate stop at the same count, so a
                    comparison across runs stays like for like.
                    (default target/overture-maps-data/overture_places.zstd.parquet)
$BENCH_COMMON_USAGE
Regression preset (--regression): --rows 100000 --warmup 18; contenders matching hardwoodRowReader(Typed|Generic)

Two modes: --gate checks the row reader, the column readers and AvroParquetReader read
identical data, then exits (no JMH); without it, the script benchmarks. Publish flow —
gate, smoke-test, measure (numbers only, no chart):
  ./run-nested.sh --gate                         # correctness, no timing
  ./run-nested.sh --warmup 1 --meas 1 --forks 1  # smoke test (throwaway)
  ./run-nested.sh --forks 5 --meas 10            # measure
For publication-grade numbers wrap the measure line in the median-of-3 tmux loop
(README, Publication runs)."

bench_parse_args "$@"
bench_build
bench_run dev.hardwood.benchmarks.nested.NestedScanBenchmark
bench_epilogue
