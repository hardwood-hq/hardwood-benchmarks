#!/usr/bin/env bash
#
# Flink SQL queries on a standalone cluster, over Parquet files read through Flink's `parquet`
# format and through `hardwood-parquet` of hardwood-flink, from local disk and from an emulated S3.
# Times whole jobs, not methods with JMH. Not part of run-regression.sh. See ./run-flink.sh --help.
#
set -euo pipefail
cd "$(dirname "$0")"
source ./bench-common.sh

FLINK_VERSION=2.3.1
FLINK_SHA512=0ae6bd6d27225048bbe9b4315d8ecb3694cba4590f5391dbea596fb9d2f34ec1a2dedca266d6eb7bef8ba4a21f3987a258ea0e8c69cf964057aa0af4303837ce
SCALE_FACTOR=3
EVENT_ROWS=10000000
MONTHS='2025-01 2025-02 2025-03'
ALL='full,window,location,q1,q6,join,nested,lookup'

BENCH_FLAGS='--workloads flink.workloads
--s3-workloads flink.s3Workloads
--data-dir data.dir
--file perf.file'
BENCH_USAGE="Flink SQL benchmark (Flink $FLINK_VERSION, two TaskManagers of two slots, parallelism 4):
Flink's parquet format and hardwood-parquet.

Usage: JAVA_HOME=<JDK 21 to 23> ./run-flink.sh [options]
  --workloads LIST     read from local disk, of $ALL
                       (default: all; '' for none)
  --s3-workloads LIST  read from the emulated S3 (default full,window,location,lookup; '' for none)
  --warmup N           unmeasured jobs per query in each cluster (default 2)
  --meas N             measured jobs per query in each cluster (default 3)
  --forks N            clusters started per format and storage (default 2)
  --include REGEX      the formats to read through, of parquet and hardwood-parquet ('^parquet\$'
                       for the former alone)
  --data-dir PATH      taxi data cache (default target/tlc-trip-record-data)
  --file PATH          Overture places file
                       (default target/overture-maps-data/overture_places.zstd.parquet)
  --machine LABEL      hardware label recorded for the chart (default: detected)
  --hardwood-version V hardwood-flink version (default: flink/pom.xml's)
  --gate               run every query once per format and storage, check that the results agree,
                       then exit (no timing, no results file)
  --help, -h           show this help

It needs Linux, Python 3.14 (python/venv.sh) to generate data, the files run-flat.sh and
run-nested.sh download, and hardwood-flink in the local repository, from
./mvnw -pl flink -am install -Dquick in a Hardwood checkout. The defaults take about 12 minutes on a
Ryzen 9 9950X. Publish flow: gate, measure, chart:
  ./run-flink.sh --gate
  ./run-flink.sh
  python3 charts/make-flink-chart.py --results-dir target"

bench_parse_args "$@"
if [[ -n "${BENCH_REGRESSION:-}" ]]; then
  echo "run-flink.sh has no regression preset" >&2
  exit 2
fi
if [[ -n "${PERF_PIN:-}${BENCH_PIN_ONLY:-}" ]]; then
  echo "run-flink.sh has no single-core pass; drop --no-pin or --pin-only" >&2
  exit 2
fi
WORKLOADS="$ALL"
S3_WORKLOADS='full,window,location,lookup'
WARMUP=2
RUNS=3
CLUSTERS=2
INCLUDE=''
TAXI_DIR="$PWD/target/tlc-trip-record-data"
PLACES="$PWD/target/overture-maps-data/overture_places.zstd.parquet"
for arg in "${ARGS[@]+"${ARGS[@]}"}"; do
  value="${arg#*=}"
  case "$arg" in
    -Dflink.workloads=*) WORKLOADS="$value" ;;
    -Dflink.s3Workloads=*) S3_WORKLOADS="$value" ;;
    -Ddata.dir=*) TAXI_DIR="$value" ;;
    -Dperf.file=*) PLACES="$value" ;;
    -Dperf.warmup=*) WARMUP="$value" ;;
    -Dperf.meas=*) RUNS="$value" ;;
    -Dperf.forks=*) CLUSTERS="$value" ;;
    -Dperf.include=*) INCLUDE="$value" ;;
    *) echo "run-flink.sh does not take $arg (try --help)" >&2; exit 2 ;;
  esac
done
[[ "$WARMUP" =~ ^[0-9]+$ && "$RUNS" =~ ^[1-9][0-9]*$ && "$CLUSTERS" =~ ^[1-9][0-9]*$ ]] \
  || { echo "--warmup takes a number from 0, --meas and --forks one from 1" >&2; exit 2; }
if [[ -n "${BENCH_GATE:-}" ]]; then WARMUP=0; RUNS=1; CLUSTERS=1; fi
WORKLOADS="${WORKLOADS// /}"
S3_WORKLOADS="${S3_WORKLOADS// /}"

in_list() { [[ ",$1," == *",$2,"* ]]; }
for w in ${WORKLOADS//,/ } ${S3_WORKLOADS//,/ }; do
  in_list "$ALL" "$w" || { echo "Unknown workload $w; one of $ALL" >&2; exit 2; }
done
FORMATS=()
for f in parquet hardwood-parquet; do
  if [[ "$f" =~ $INCLUDE ]]; then FORMATS+=("$f"); fi
done
if (( ${#FORMATS[@]} == 0 )); then echo "--include $INCLUDE matches neither parquet nor hardwood-parquet" >&2; exit 2; fi

: "${JAVA_HOME:?set it to a JDK 21 to 23, which Flink 2.3 runs on}"
java_major="$("$JAVA_HOME/bin/java" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p')"
if (( java_major < 21 || java_major > 23 )); then
  echo "JAVA_HOME is a JDK $java_major; Flink 2.3 and hardwood-flink need 21 to 23" >&2
  exit 2
fi

BASE="$PWD/target/flink"
DIST="$BASE/flink-$FLINK_VERSION"
DATA="$PWD/target/s3-env/data/flink"   # served as s3://flink/ and read as local files
OUT="$BASE/run"
PORT=8081
S3_PORT=18085                          # flink/s3-listing.sh

# ---- what a run needs -------------------------------------------------------------------------

mkdir -p "$BASE" "$DATA"
if [ ! -d "$DIST" ]; then
  curl -fsSL -o "$BASE/flink.tgz" "https://archive.apache.org/dist/flink/flink-$FLINK_VERSION/flink-$FLINK_VERSION-bin-scala_2.12.tgz"
  echo "$FLINK_SHA512  $BASE/flink.tgz" | sha512sum -c --quiet
  rm -rf "$BASE/extract"
  mkdir "$BASE/extract"
  tar -xzf "$BASE/flink.tgz" -C "$BASE/extract"
  mv "$BASE/extract/flink-$FLINK_VERSION" "$DIST"
  rm -r "$BASE/extract" "$BASE/flink.tgz"
fi
mvn_args=()
if [[ -n "${BENCH_HARDWOOD_VERSION:-}" ]]; then mvn_args+=("-Dhardwood.version=$BENCH_HARDWOOD_VERSION"); fi
./mvnw -q -ntp -f flink/pom.xml "-Dflink.version=$FLINK_VERSION" "${mvn_args[@]+"${mvn_args[@]}"}" clean package

needs() { # workload...
  local w
  for w in "$@"; do
    if in_list "$WORKLOADS,$S3_WORKLOADS" "$w"; then return 0; fi
  done
  return 1
}
# Makes the directory of a table hold the given files alone, as Flink reads all that are in it.
copy() { # table, the script that downloads the files, file...
  local dir="$DATA/$1" script="$2" file old
  shift 2
  mkdir -p "$dir"
  for old in "$dir"/*; do
    [[ " ${*##*/} " == *" ${old##*/} "* ]] || rm -f "$old"
  done
  for file in "$@"; do
    [ -f "$file" ] || { echo "Missing $file; $script downloads it" >&2; exit 1; }
    cmp -s "$file" "$dir/${file##*/}" || cp "$file" "$dir/"
  done
}
# A generated table is kept while the parameter it was generated with stays the same.
generate() { # table, parameter
  if [ "$(cat "$DATA/.$1" 2> /dev/null)" != "$2" ]; then
    rm -rf "${DATA:?}/.$1" "${DATA:?}/$1"
    "$(python/venv.sh python/requirements.txt target/venvs)/bin/python" flink/generate.py "$1" "$2" "$DATA"
    echo "$2" > "$DATA/.$1"
  fi
}
if needs full window location; then
  months=()
  for month in $MONTHS; do months+=("$TAXI_DIR/yellow_tripdata_$month.parquet"); done
  copy taxi "./run-flat.sh --start ${MONTHS%% *} --end ${MONTHS##* } --gate" "${months[@]}"
fi
if needs nested; then copy places "./run-nested.sh --gate" "$PLACES"; fi
if needs q1 q6 join; then generate lineitem "$SCALE_FACTOR"; fi
if needs join; then generate supplier "$SCALE_FACTOR"; fi
if needs lookup; then generate events "$EVENT_ROWS"; fi

# ---- queries ----------------------------------------------------------------------------------

# Every query is an aggregate over the columns it reads: Flink's rows are lazy, so a field no
# operator reads would not be decoded, and a sink would be timed with the read.
query() { # workload
  local some="SELECT SUM(passenger_count), SUM(trip_distance), SUM(fare_amount) FROM taxi"
  case "$1" in
    full) echo "SELECT SUM(VendorID), MAX(tpep_pickup_datetime), MAX(tpep_dropoff_datetime), SUM(passenger_count),
  SUM(trip_distance), SUM(RatecodeID), SUM(CHAR_LENGTH(store_and_fwd_flag)), SUM(PULocationID), SUM(DOLocationID),
  SUM(payment_type), SUM(fare_amount), SUM(extra), SUM(mta_tax), SUM(tip_amount), SUM(tolls_amount),
  SUM(improvement_surcharge), SUM(total_amount), SUM(congestion_surcharge), SUM(Airport_fee), SUM(cbd_congestion_fee) FROM taxi" ;;
    window) echo "$some WHERE tpep_pickup_datetime >= TIMESTAMP '2025-01-25 00:00:00' AND tpep_pickup_datetime < TIMESTAMP '2025-02-01 00:00:00'" ;;
    location) echo "$some WHERE PULocationID = 132" ;;
    q1) echo "SELECT l_returnflag, l_linestatus, SUM(l_quantity), SUM(l_extendedprice), SUM(l_extendedprice * (1 - l_discount)),
  SUM(l_extendedprice * (1 - l_discount) * (1 + l_tax)), AVG(l_quantity), AVG(l_extendedprice), AVG(l_discount), COUNT(*)
  FROM lineitem WHERE l_shipdate <= DATE '1998-09-02' GROUP BY l_returnflag, l_linestatus ORDER BY l_returnflag, l_linestatus" ;;
    q6) echo "SELECT SUM(l_extendedprice * l_discount) FROM lineitem WHERE l_shipdate >= DATE '1994-01-01'
  AND l_shipdate < DATE '1995-01-01' AND l_discount BETWEEN 0.05 AND 0.07 AND l_quantity < 24" ;;
    join) echo "SELECT s_nationkey, COUNT(*), SUM(l_extendedprice) FROM lineitem JOIN supplier ON l_suppkey = s_suppkey
  GROUP BY s_nationkey ORDER BY s_nationkey" ;;
    nested) echo "SELECT SUM(CHAR_LENGTH(p.names.\`primary\`)), SUM(CHAR_LENGTH(p.taxonomy.\`primary\`)), SUM(CARDINALITY(p.taxonomy.hierarchy)),
  SUM(CARDINALITY(websites)), SUM(CHAR_LENGTH(websites[1])), SUM(CARDINALITY(addresses)), MAX(addresses[1].locality), COUNT(addresses[1].country) FROM places p" ;;
    lookup) echo "SELECT COUNT(*), MAX(event_time), MAX(user_id), MAX(status), MAX(duration_ms), MAX(service) FROM events
  WHERE trace_id = '$(cat "$DATA/events.trace_id")'" ;;
  esac
}
table() { # name, location, format, columns
  echo "CREATE TABLE $1 ($4) WITH ('connector' = 'filesystem', 'path' = '$2/$1', 'format' = '$3');"
}
statements() { # location, format, workloads
  local w i phase
  echo "SET 'execution.runtime-mode' = 'batch';"
  echo "SET 'sql-client.execution.result-mode' = 'tableau';"
  echo "SET 'parallelism.default' = '4';"
  table taxi "$1" "$2" "VendorID INT, tpep_pickup_datetime TIMESTAMP(6), tpep_dropoff_datetime TIMESTAMP(6), passenger_count BIGINT,
  trip_distance DOUBLE, RatecodeID BIGINT, store_and_fwd_flag STRING, PULocationID INT, DOLocationID INT, payment_type BIGINT,
  fare_amount DOUBLE, extra DOUBLE, mta_tax DOUBLE, tip_amount DOUBLE, tolls_amount DOUBLE, improvement_surcharge DOUBLE,
  total_amount DOUBLE, congestion_surcharge DOUBLE, Airport_fee DOUBLE, cbd_congestion_fee DOUBLE"
  table lineitem "$1" "$2" "l_suppkey BIGINT, l_quantity DECIMAL(15, 2), l_extendedprice DECIMAL(15, 2), l_discount DECIMAL(15, 2),
  l_tax DECIMAL(15, 2), l_returnflag STRING, l_linestatus STRING, l_shipdate DATE"
  table supplier "$1" "$2" "s_suppkey BIGINT, s_nationkey INT"
  table places "$1" "$2" "names ROW<\`primary\` STRING>, taxonomy ROW<\`primary\` STRING, hierarchy ARRAY<STRING>>, websites ARRAY<STRING>,
  addresses ARRAY<ROW<freeform STRING, locality STRING, postcode STRING, region STRING, country STRING>>"
  table events "$1" "$2" "trace_id STRING, event_time TIMESTAMP(6), user_id BIGINT, status INT, duration_ms DOUBLE, service STRING"
  for w in ${3//,/ }; do
    for (( i = 1; i <= WARMUP + RUNS; i++ )); do
      phase=run
      if (( i <= WARMUP )); then phase=warmup; fi
      echo "SET 'pipeline.name' = '$w/$phase/$i';"
      echo "$(query "$w");"
    done
  done
}

# ---- clusters ---------------------------------------------------------------------------------

unset HTTP_PROXY HTTPS_PROXY http_proxy https_proxy   # everything below is on the loopback interface
export LC_ALL=C.UTF-8
export TZ=UTC                                         # both formats read timestamps in the JVM's time zone
F="$BASE/cluster"
export FLINK_PID_DIR="$BASE/pid"
S3_UP=0
SAMPLER_PID=''
CLUSTER_UP=0
stop_all() {
  if [ -n "$SAMPLER_PID" ]; then kill "$SAMPLER_PID" 2> /dev/null || true; fi
  if (( CLUSTER_UP )); then "$F/bin/stop-cluster.sh" > /dev/null || true; fi
  if (( S3_UP )); then flink/s3-listing.sh stop; fi
}
bench_on_exit stop_all

PIN=()
if command -v taskset > /dev/null; then PIN=(taskset -c "$(./s3-env.sh bench-cpus)"); fi

# One cluster: its jobs, one after the other, and what report.py needs about them.
session() { # number, storage, format
  local name="$1-$2-$3" i location="file://$DATA" workloads="$WORKLOADS" toxiproxy=''
  if [ "$2" = s3 ]; then
    location='s3://flink'
    workloads="$S3_WORKLOADS"
    toxiproxy="$(cat target/s3-env/toxiproxy.pid)"
  fi
  rm -rf "$F" "$FLINK_PID_DIR"
  cp -r "$DIST" "$F"
  mkdir -p "$FLINK_PID_DIR" "$F/plugins/s3"
  cp "$F/opt/flink-s3-fs-hadoop-$FLINK_VERSION.jar" "$F/plugins/s3/"
  cp flink/target/lib/*.jar "$F/lib/"
  HADOOP_CLASSPATH="$(printf '%s:' "$PWD"/flink/target/hadoop/*.jar)"
  export HADOOP_CLASSPATH
  sed -i -e 's/numberOfTaskSlots: 1/numberOfTaskSlots: 2/' -e 's/size: 1728m/size: 4g/' "$F/conf/config.yaml"
  printf 'localhost\nlocalhost\n' > "$F/conf/workers"
  cat >> "$F/conf/config.yaml" <<CONF

s3.endpoint: http://127.0.0.1:$S3_PORT
s3.endpoint.region: us-east-1
s3.path.style.access: true
s3.access-key: access
s3.secret-key: secret
s3.experimental.input.fadvise: random
s3.change.detection.mode: none
s3.change.detection.version.required: false
CONF
  statements "$location" "$3" "$workloads" > "$OUT/$name.sql"
  CLUSTER_UP=1
  "${PIN[@]+"${PIN[@]}"}" "$F/bin/start-cluster.sh" > "$OUT/$name.start"
  for (( i = 0; i < 60; i++ )); do
    curl -s "localhost:$PORT/overview" | grep -q '"taskmanagers":2' && break
    sleep 1
  done
  curl -s "localhost:$PORT/overview" | grep -q '"taskmanagers":2' || { echo "The cluster did not start; see $F/log" >&2; exit 1; }
  python3 flink/sample.py "$OUT/$name.csv" "$(paste -sd, "$FLINK_PID_DIR"/*taskexecutor.pid)" $toxiproxy &
  SAMPLER_PID=$!
  timeout 900 "${PIN[@]+"${PIN[@]}"}" "$F/bin/sql-client.sh" -f "$OUT/$name.sql" > "$OUT/$name.out" 2>&1 \
    || { echo "The SQL client failed; see $OUT/$name.out" >&2; exit 1; }
  sleep 0.2
  kill "$SAMPLER_PID"
  SAMPLER_PID=''
  curl -fsS "localhost:$PORT/jobs/overview" > "$OUT/$name.json"
  "$F/bin/stop-cluster.sh" > /dev/null
  CLUSTER_UP=0
  echo "$(date +%T) $name"
}

# The jobs would run on a cluster that is there already.
if curl -s -o /dev/null "localhost:$PORT"; then
  echo "Port $PORT is taken. If a killed run left its cluster there: FLINK_PID_DIR=$FLINK_PID_DIR $F/bin/stop-cluster.sh" >&2
  exit 1
fi
BENCH_RESULTS=target/bench-throughput-FlinkSql.tsv
BENCH_META=target/bench-meta-FlinkSql.tsv
if [[ -z "${BENCH_GATE:-}" ]]; then rm -f "$BENCH_RESULTS" "$BENCH_META"; fi
rm -rf "$OUT"
mkdir -p "$OUT"
STORAGES=()
if [ -n "$WORKLOADS" ]; then STORAGES+=(local); fi
if [ -n "$S3_WORKLOADS" ]; then
  STORAGES+=(s3)
  S3_UP=1
  flink/s3-listing.sh start
fi
for (( n = 1; n <= CLUSTERS; n++ )); do
  order=("${FORMATS[@]}")
  # the formats take turns to go first
  if (( n % 2 == 0 && ${#FORMATS[@]} == 2 )); then order=(hardwood-parquet parquet); fi
  for storage in "${STORAGES[@]}"; do
    for format in "${order[@]}"; do session "$n" "$storage" "$format"; done
  done
done

if [[ -n "${BENCH_GATE:-}" ]]; then
  python3 flink/report.py "$OUT"
  exit
fi
python3 flink/report.py "$OUT" "$BENCH_RESULTS" "$BENCH_META"
{
  printf 'flink\t%s\n' "$FLINK_VERSION"
  printf 'scaleFactor\t%s\n' "$SCALE_FACTOR"
  printf 'eventRows\t%s\n' "$EVENT_ROWS"
  printf 'fixture\t%s\n' "$(cd "$DATA" && find . -name '*.parquet' -printf '%P:%s\n' | sort | paste -sd,)"
  if (( S3_UP )); then printf 's3\t%s\n' "$(./s3-env.sh settings s3)"; fi
  printf 'java\t%s\n' "$("$JAVA_HOME/bin/java" -XshowSettings:properties -version 2>&1 \
    | sed -n -e 's/^ *java.vendor = //p' -e 's/^ *java.version = //p' | paste -sd'|' | sed 's/\(.*\)|\(.*\)/Java \2 (\1)/')"
  printf 'hardwood\t%s\n' "$(unzip -p flink/target/lib/hardwood-core-*.jar META-INF/MANIFEST.MF | tr -d '\r' \
    | sed -n -e 's/^Implementation-Build: /2 /p' -e 's/^Implementation-Version: /1 /p' | sort | cut -d' ' -f2 | paste -sd'|' | sed 's/\(.*\)|\(.*\)/\1 (\2)/')"
  printf 'machine\t%s\n' "$(bench_machine)"
  printf 'preset\tnone\n'
} >> "$BENCH_META"
