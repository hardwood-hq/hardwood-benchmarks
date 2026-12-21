#!/usr/bin/env bash
#
# Flat write benchmark (regression-only): taxi-shaped records written to memory through
# Hardwood's column writer and row writer, and the last million rows of NYC taxi 2025-01
# through the column writer, SNAPPY and ZSTD. See ./run-write.sh --help.
#
set -euo pipefail
cd "$(dirname "$0")"
source ./bench-common.sh

BENCH_PACKAGE='write'
BENCH_REGRESSION_PRESET='--rows 500000 --codec ZSTD --warmup 12'
BENCH_REGRESSION_WARMUP_FOR='hardwoodRow=15'
BENCH_REGRESSION_INCLUDE='hardwood'
BENCH_QUICK_INCLUDE='hardwoodColumnar'
BENCH_FLAGS='--rows perf.rows
--codec perf.param'
BENCH_USAGE="Write benchmark, regression-only (generated taxi-shaped records, and NYC taxi 2025-01,
written to memory).

Usage: ./run-write.sh [options]
  --rows N              generated records per file (default 500000); the taxi file is
                        always its last 1,000,000 rows
  --codec VALUE         restrict to one codec: SNAPPY | ZSTD (default: both)
$BENCH_COMMON_USAGE
Regression preset (--regression): --rows 500000 --codec ZSTD --warmup 12, hardwoodRow 15;
contenders matching hardwood
Quick profile (run-regression.sh --profile quick): contenders matching hardwoodColumnar

Every contender is Hardwood. Before timing, each API's file is read back and checked column
by column, and so is the taxi file; --gate does only that. The produced compressed column-chunk
bytes of each codec's file are recorded in the meta sidecar (bytes.SNAPPY, bytes.ZSTD,
bytes.taxi-SNAPPY, bytes.taxi-ZSTD), so a version that
writes larger files shows there even where the time does not move. Needs Hardwood's writer
(1.1.0.Beta1 and later)."

bench_parse_args "$@"
bench_build
bench_run dev.hardwood.benchmarks.write.WriteBenchmark
bench_epilogue
