#!/usr/bin/env bash
#
# Nullable scan benchmark (regression-only): a full read of three optional fixed-width
# columns whose nulls fall at random rows, under PLAIN, BYTE_STREAM_SPLIT and a dictionary.
# See ./run-nullable.sh --help.
#
set -euo pipefail
cd "$(dirname "$0")"
source ./bench-common.sh

BENCH_PACKAGE='nullable'
BENCH_REGRESSION_PRESET='--warmup 11'
BENCH_REGRESSION_INCLUDE='hardwood'
BENCH_FLAGS='--nulls perf.nulls'
BENCH_USAGE="Nullable scan benchmark, regression-only (two generated files of 5M rows, uncompressed,
one with 10 % and one with 50 % nulls, drawn at random per row and column): plain, an
optional DOUBLE stored PLAIN; split, an optional DOUBLE stored BYTE_STREAM_SPLIT; dict, an
optional INT64 of 1,000 distinct values, dictionary-encoded.

Usage: ./run-nullable.sh [options]
  --nulls LIST          comma-separated null percentages: 10, 50 (default: both)
$BENCH_COMMON_USAGE
Regression preset (--regression): --warmup 11; contenders matching hardwood

Contender: hardwoodColumns (column readers over the three columns, summing the raw bits of
every non-null value, masked by the validity bitmap), once per null percentage. --gate checks that every column chunk is
stored as its column's name says and that the read agrees with parquet-java, then exits."

bench_parse_args "$@"
bench_build
bench_run dev.hardwood.benchmarks.nullable.NullableScanBenchmark
bench_epilogue
