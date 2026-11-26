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
QUERY='full,narrow,window,location,positive'
STORAGE='local'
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
  --query LIST        full (all 20 columns), narrow (3 columns), and narrow under a filter:
                      window (one week), location (one pickup zone), positive (fares > 0)
                      (default $QUERY)
  --storage LIST      local (a copy in java.io.tmpdir), s3 (Flink's native S3 file system,
                      reading the s3-env.sh S3Proxy directly) and/or s3a (flink-s3-fs-hadoop,
                      random input policy, through s3-env.sh's Toxiproxy; Java 21 to 23)
                      (default $STORAGE)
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
        --storage) STORAGE="$2"; shift 2 ;;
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

# With s3 or s3a, the endpoint runs on one core (s3-env.sh) and the benchmark on the others, as
# in run-s3.sh, and an endpoint started here is stopped on exit. s3 reads S3Proxy directly and
# s3a reads it through Toxiproxy (BENCHMARKS.md). S3A's Hadoop 3.3 fails on Java 24 and later.
PIN=()
S3_ARGS=''
if [[ ",$STORAGE," == *,s3,* || ",$STORAGE," == *,s3a,* ]]; then
    if [[ ",$STORAGE," == *,s3a,* ]]; then
        java_major="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p')"
        if (( java_major > 23 )); then
            echo "--storage s3a needs Java 21 to 23 (flink-s3-fs-hadoop's Hadoop 3.3), not $java_major" >&2
            exit 2
        fi
    fi
    if [[ "$(./s3-env.sh status)" != running ]]; then
        ./s3-env.sh start
        trap './s3-env.sh stop' EXIT
    fi
    S3_ARGS="-Dperf.s3.directEndpoint=http://127.0.0.1:18080 -Dperf.s3.shapedEndpoint=http://127.0.0.1:18081"
    S3_ARGS+=" -Dperf.s3.dataDir=$PWD/target/s3-env/data"
    if command -v taskset > /dev/null 2>&1; then
        env_cpu="$(./s3-env.sh cpu)"
        cpus=''
        for (( c = 0; c < $(nproc --all); c++ )); do
            if (( c != env_cpu )); then cpus="${cpus:+$cpus,}$c"; fi
        done
        PIN=(taskset -c "$cpus")
    fi
fi

./mvnw -q -ntp -f flink/pom.xml process-resources compile dependency:build-classpath -Dmdep.outputFile="$PWD/flink/target/cp.txt"
# The benchmark reaches nothing but the loopback endpoint, while S3A's AWS SDK would send its
# requests through a proxy named in the environment.
"${PIN[@]+"${PIN[@]}"}" env -u HTTP_PROXY -u HTTPS_PROXY -u http_proxy -u https_proxy java -cp "flink/target/classes:$(cat flink/target/cp.txt)" org.openjdk.jmh.Main FlinkScanBenchmark \
    -p "query=$QUERY" -p "parallelism=$PARALLELISM" -p "storage=$STORAGE" \
    -jvmArgsAppend "-Ddata.dir=$DATA_DIR -Dperf.months=$MONTHS $S3_ARGS" \
    "${JMH_ARGS[@]+"${JMH_ARGS[@]}"}"
