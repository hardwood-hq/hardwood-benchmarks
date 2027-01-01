#!/usr/bin/env bash
#
# Iceberg table scans: a month of NYC Yellow Taxi trips, with and without deletes, TPC-H lineitem
# and Overture Maps places, read into records through iceberg-java's IcebergGenerics and through
# HardwoodGenerics of hardwood-iceberg-java. A Maven project of its own under iceberg/, as Iceberg
# brings its own parquet-java and Hadoop. Not part of run-regression.sh. See ./run-iceberg.sh --help.
#
set -euo pipefail
cd "$(dirname "$0")"
source ./bench-common.sh

# Both libraries read on the calling thread, so there is no single-core pass.
BENCH_SINGLE_CORE=0
BENCH_FLAGS='--scan perf.param
--data-dir data.dir'
BENCH_USAGE="Iceberg table scan benchmark (taxi, lineitem and Overture places tables, IcebergGenerics and HardwoodGenerics).

Usage: ./run-iceberg.sh [options]
  --scan NAME       one of TAXI, TAXI_FILTER, LINEITEM, PLACES, DELETION_VECTOR,
                    DELETION_VECTOR_RUNS, REWRITTEN, REWRITTEN_RUNS
                    (default: all, the last two with Hardwood only)
  --data-dir PATH   taxi data cache (default target/tlc-trip-record-data)
$BENCH_COMMON_USAGE

The first run writes the tables to target/iceberg-tables, for which it needs Python 3.14
(python/venv.sh) and downloads the Overture places file (about 650 MB) to
target/overture-maps-data unless it is there. hardwood-iceberg-java must be in the local repository, from
./mvnw -pl iceberg-java -am install -Dquick in a Hardwood checkout.

Two modes: --gate checks that both libraries return the same rows, then exits (no JMH);
without it, the script benchmarks. Publish flow: gate, smoke-test, measure, chart:
  ./run-iceberg.sh --gate                                       # correctness, no timing
  ./run-iceberg.sh --scan TAXI --warmup 1 --meas 1              # smoke test (throwaway)
  ./run-iceberg.sh --forks 5 --meas 10                          # measure
  python3 charts/make-iceberg-chart.py --results-dir target     # chart"

bench_parse_args "$@"
if [[ -n "${BENCH_REGRESSION:-}" ]]; then
  echo "run-iceberg.sh has no regression preset" >&2
  exit 2
fi
bench_build_project iceberg

# The tables name their files by absolute path, so tables of another location are written anew, as
# are those of a run that did not finish them or that had no table of places yet.
TABLES="$PWD/target/iceberg-tables"
if [[ "$(cat "$TABLES/.written-to" 2> /dev/null)" != "$TABLES" || ! -d "$TABLES/places" ]]; then
  python="$(python/venv.sh python/requirements.txt target/venvs)/bin/python"
  # a download that fails leaves the tables there are
  java "${ARGS[@]+"${ARGS[@]}"}" -cp "$CP" dev.hardwood.benchmarks.iceberg.IcebergTables
  rm -rf "$TABLES"
  mkdir -p "$TABLES"
  "$python" - "$TABLES/lineitem-source.parquet" <<'PY'
import sys
import duckdb

con = duckdb.connect()
con.execute("INSTALL tpch; LOAD tpch")
con.execute("CALL dbgen(sf=1)")
con.execute("COPY lineitem TO '{}' (FORMAT parquet, COMPRESSION zstd)".format(sys.argv[1].replace("'", "''")))
PY
  java "${ARGS[@]+"${ARGS[@]}"}" -cp "$CP" dev.hardwood.benchmarks.iceberg.IcebergTables "$TABLES/lineitem-source.parquet"
  rm "$TABLES/lineitem-source.parquet"
  echo "$TABLES" > "$TABLES/.written-to"
fi

bench_run dev.hardwood.benchmarks.iceberg.IcebergScanBenchmark
bench_epilogue
