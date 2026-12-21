#!/usr/bin/env bash
#
# Mixed read benchmark (regression-only): a top-level column read beside a struct's leaf or a
# list, by row and by column, unfiltered and filtered. See ./run-mixed.sh --help.
#
set -euo pipefail
cd "$(dirname "$0")"
source ./bench-common.sh

BENCH_PACKAGE='mixed'
BENCH_REGRESSION_PRESET='--warmup 10'
BENCH_REGRESSION_WARMUP_FOR='hardwoodColumnIdCity=18 hardwoodColumnIdCityFiltered=18'
BENCH_REGRESSION_INCLUDE='hardwood(Row|Column)Id(City|Tags)'
BENCH_FLAGS=''
BENCH_USAGE="Mixed read benchmark, regression-only (one generated file of 2M rows, uncompressed,
PLAIN: id, a required INT64; address, an optional struct whose optional INT32 city is null
in about 2 % of rows; tags, a required list of one to eight INT32; code, an optional INT32
holding each row's address.city as a top-level column).

Usage: ./run-mixed.sh [options]
$BENCH_COMMON_USAGE
Regression preset (--regression): --warmup 10, hardwoodColumnIdCity and
hardwoodColumnIdCityFiltered 18; contenders matching
hardwood(Row|Column)Id(City|Tags), the eight two-column reads; the baselines and
hardwoodRowIdCode, references for comparisons within one version, run outside it

Contenders, each through the row reader (hardwoodRow...) and the column readers
(hardwoodColumn..., one ColumnReaders over both columns), summing id and the second
column's present values:
  ...Id                     id alone, the baseline for the reads below
  ...IdCity, ...Filtered    id and address.city
  ...IdTags, ...Filtered    id and tags
  hardwoodRowIdCode         id and code, the reference for hardwoodRowIdCity: the same
                            values read as a top-level column
Filtered reads keep id > 0, about half the rows. --gate checks that every column is PLAIN
without a dictionary and that every contender agrees with parquet-java, then exits."

bench_parse_args "$@"
bench_build
bench_run dev.hardwood.benchmarks.mixed.MixedReadBenchmark
bench_epilogue
