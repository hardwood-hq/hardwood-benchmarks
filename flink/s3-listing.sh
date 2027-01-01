#!/usr/bin/env bash
#
# The S3 endpoint of run-flink.sh, in addition to s3-env.sh's: Flink lists a table's
# directory, which the static file server behind s3-env.sh's read port does not answer. So a
# filesystem-backed S3Proxy serves the same files (target/s3-env/data/), directly on port 18084 and
# on port 18085 through s3-env.sh's Toxiproxy, with the latency and bandwidth of its read port, on
# the cores s3-env.sh keeps for the endpoint.
#
#   flink/s3-listing.sh start | stop
#
# start starts s3-env.sh if it is not running, and stop then stops it.
set -euo pipefail
cd "$(dirname "$0")/.."

DIR="$PWD/target/s3-env"
PORT=18084
SHAPED_PORT=18085
TOXI=http://127.0.0.1:18474
PID="$DIR/s3proxy-listing.pid"
OWNS="$DIR/s3-listing.started-s3-env"

stop() {
    if [ -f "$PID" ]; then
        kill "$(cat "$PID")" 2> /dev/null || true
        rm -f "$PID"
        curl -s -X DELETE "$TOXI/proxies/s3-listing" -o /dev/null || true
    fi
    if [ -f "$OWNS" ]; then
        ./s3-env.sh stop
        rm -f "$OWNS"
    fi
}

start() {
    stop
    trap stop EXIT
    if [[ "$(./s3-env.sh status)" != running ]]; then
        ./s3-env.sh start
        touch "$OWNS"
    fi
    cat > "$DIR/s3proxy-listing.conf" <<CONF
s3proxy.endpoint=http://127.0.0.1:$PORT
s3proxy.authorization=aws-v2-or-v4
s3proxy.identity=access
s3proxy.credential=secret
jclouds.provider=filesystem
jclouds.filesystem.basedir=$DIR/data
CONF
    if curl -s -o /dev/null "http://127.0.0.1:$PORT/"; then
        echo "s3-listing: port $PORT is taken" >&2
        exit 1
    fi
    local pin=() settings latency bandwidth up=0
    if command -v taskset > /dev/null; then pin=(taskset -c "$(./s3-env.sh cpus)"); fi
    "${pin[@]+"${pin[@]}"}" "${JAVA_HOME:+$JAVA_HOME/bin/}java" -jar "$DIR"/s3proxy-*.jar --properties "$DIR/s3proxy-listing.conf" \
        > "$DIR/s3proxy-listing.log" 2>&1 &
    echo $! > "$PID"
    for _ in $(seq 60); do
        if curl -s -o /dev/null "http://127.0.0.1:$PORT/"; then up=1; break; fi
        sleep 0.5
    done
    (( up )) || { echo "s3-listing: S3Proxy did not come up; see $DIR/s3proxy-listing.log" >&2; exit 1; }
    settings="$(./s3-env.sh settings s3)"
    read -r latency bandwidth <<< "$settings"
    curl -fsS "$TOXI/proxies" -o /dev/null -d "{\"name\":\"s3-listing\",\"listen\":\"127.0.0.1:$SHAPED_PORT\",\"upstream\":\"127.0.0.1:$PORT\"}"
    curl -fsS "$TOXI/proxies/s3-listing/toxics" -o /dev/null -d "{\"type\":\"latency\",\"stream\":\"downstream\",\"attributes\":{\"latency\":$latency}}"
    curl -fsS "$TOXI/proxies/s3-listing/toxics" -o /dev/null -d "{\"type\":\"bandwidth\",\"stream\":\"downstream\",\"attributes\":{\"rate\":$bandwidth}}"
    echo "s3-listing: http://127.0.0.1:$SHAPED_PORT (${latency} ms, ${bandwidth} KB/s per connection)"
    trap - EXIT
}

case "${1:-}" in
    start) start ;;
    stop) stop ;;
    *) echo "usage: $0 start | stop" >&2; exit 2 ;;
esac
