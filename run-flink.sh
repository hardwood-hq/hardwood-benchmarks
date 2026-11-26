#!/usr/bin/env bash
#
# Flink SQL scan (mixed-use): NYC Yellow Taxi months read on a Flink MiniCluster through
# Flink's `parquet` format and Hardwood's `hardwood-parquet`. A project of its own under
# flink/, as Flink's classpath must stay apart from the main project's. See ./run-flink.sh --help.
#
set -euo pipefail
cd "$(dirname "$0")"

MONTHS='2025-01,2025-02,2025-03'
PARALLELISM='1'
QUERY='full,narrow'
DATA_DIR="$PWD/target/tlc-trip-record-data"
JMH_ARGS=()

usage() {
    cat <<USAGE
Flink SQL scan, mixed-use: a batch job per invocation on a MiniCluster, reading taxi months
through Flink's parquet format and hardwood-parquet (the hardwood-flink module), folding the
columns into aggregates. Each trial first checks both formats agree.

Usage: ./run-flink.sh [options] [-- JMH options]
  --months LIST       comma-separated 2025 months (default $MONTHS)
  --parallelism LIST  comma-separated job parallelisms (default $PARALLELISM)
  --query LIST        full (all 20 columns) and/or narrow (3 columns) (default $QUERY)
  --data-dir PATH     taxi data cache (default target/tlc-trip-record-data)

Needs hardwood-flink 1.1.0-SNAPSHOT in the local repository: ./mvnw -pl flink -am install
-DskipTests in the Hardwood checkout. The months are copied to java.io.tmpdir before timing.
USAGE
}

while [ $# -gt 0 ]; do
    case "$1" in
        --months) MONTHS="$2"; shift 2 ;;
        --parallelism) PARALLELISM="$2"; shift 2 ;;
        --query) QUERY="$2"; shift 2 ;;
        --data-dir) DATA_DIR="$2"; shift 2 ;;
        --help|-h) usage; exit 0 ;;
        --) shift; JMH_ARGS=("$@"); break ;;
        *) echo "Unknown option: $1" >&2; usage >&2; exit 1 ;;
    esac
done

IFS=',' read -ra months <<< "$MONTHS"
for month in "${months[@]}"; do
    if [ ! -f "$DATA_DIR/yellow_tripdata_$month.parquet" ]; then
        echo "Missing $DATA_DIR/yellow_tripdata_$month.parquet; ./run-flat.sh --start $month --end $month --gate downloads it" >&2
        exit 1
    fi
done

./mvnw -q -ntp -f flink/pom.xml compile dependency:build-classpath -Dmdep.outputFile="$PWD/flink/target/cp.txt"
java -cp "flink/target/classes:$(cat flink/target/cp.txt)" org.openjdk.jmh.Main FlinkScanBenchmark \
    -p "query=$QUERY" -p "parallelism=$PARALLELISM" \
    -jvmArgsAppend "-Ddata.dir=$DATA_DIR -Dperf.months=$MONTHS" \
    "${JMH_ARGS[@]+"${JMH_ARGS[@]}"}"
