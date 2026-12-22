#!/usr/bin/env bash
#
# Scattered filter benchmark (regression-only): a filter over three columns whose few matches
# are spread over every page, through the column readers. See ./run-scattered.sh --help.
#
set -euo pipefail
cd "$(dirname "$0")"
source ./bench-common.sh

BENCH_PACKAGE='scattered'
BENCH_REGRESSION_PRESET='--warmup 20'
BENCH_REGRESSION_INCLUDE='hardwoodColumns$'
BENCH_FLAGS=''
BENCH_USAGE="Scattered filter benchmark, regression-only (generated event log of 10M rows in
16 MB row groups, SNAPPY).

Usage: ./run-scattered.sh [options]
$BENCH_COMMON_USAGE
Regression preset (--regression): --warmup 20; the one contender, hardwoodColumns

SELECT event_time, amount WHERE amount >= 200 AND amount < 475 AND latency_ms < 250 AND
category < 7, through one ColumnReaders. The filter columns are uniform random, so about
1.9 % of the rows match, in every page. --gate checks that share and that the read agrees
with parquet-java, then exits."

bench_parse_args "$@"
bench_build
bench_run dev.hardwood.benchmarks.scattered.ScatteredFilterBenchmark
bench_epilogue
