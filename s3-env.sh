#!/usr/bin/env bash
#
# A local, latency-emulating S3 endpoint for run-s3.sh and run-s3-write.sh: servers behind
# Toxiproxy, which adds a first-byte latency and a per-connection bandwidth cap. All three
# processes (Caddy, S3Proxy and Toxiproxy) run on the loopback interface, pinned to two cores
# where taskset exists, and live under target/s3-env/ (downloaded on first use). Nothing is
# installed.
#
#   ./s3-env.sh start | stop | status | settings [s3|s3-write] | describe [s3|s3-write]
#             | cpus | bench-cpus
#
# Reads (run-s3.sh) go through port 18081 to Caddy, a static file server over target/s3-env/data/:
# a read sends nothing but signed GETs of a byte range or a suffix range to path-style URLs
# (/<bucket>/<key>), which Caddy answers as HTTP range requests, ignoring the signature. A server
# with a JIT would keep getting faster for minutes into a run, and its forks with it. Its toxics
# shape responses only. Writes (run-s3-write.sh) go through port 18082 to S3Proxy (the version
# the Hardwood S3 tests run as a container), holding objects in memory (the transient provider),
# so that completing a multipart upload costs no copy of the whole object on disk, which S3 does
# not pay either; its toxics add the same latency to each response and cap the bandwidth of
# request bodies, the direction an upload's bytes travel.
#
# S3_LATENCY_MS (default 30) and S3_BANDWIDTH_KBPS (default 81920, i.e. 80 MB/s per connection)
# set the emulated storage, and S3_ENV_CPUS (default: the last two online cores) the cores the
# processes run on. `settings` prints the latency and bandwidth the running endpoint applies on
# the read port, or on the write port with `settings s3-write`; `describe` the servers behind
# that port, their versions and core count, for a benchmark's meta sidecar; `cpus` the
# endpoint's cores and `bench-cpus` the online cores it leaves to a benchmark.
set -euo pipefail
cd "$(dirname "$0")"

S3PROXY_VERSION=3.1.0
TOXIPROXY_VERSION=2.12.0
CADDY_VERSION=2.11.9
DIR="$PWD/target/s3-env"
DATA="$DIR/data"
CADDY_PORT=18080
S3PROXY_WRITE_PORT=18083
TOXI_API_PORT=18474
S3_PORT=18081
S3_WRITE_PORT=18082
LATENCY_MS="${S3_LATENCY_MS:-30}"
BANDWIDTH_KBPS="${S3_BANDWIDTH_KBPS:-81920}"

if [[ -n "${S3_ENV_CPU:-}" ]]; then
  echo "s3-env: S3_ENV_CPU is now S3_ENV_CPUS, a list of cores such as 6,7 or 6-7" >&2
  exit 2
fi

# The cores of a taskset list such as 0-3,6, one per line; fails on anything else.
expand_cpus() {
  local part
  IFS=, read -ra parts <<< "$1"
  for part in "${parts[@]}"; do
    if [[ "$part" =~ ^[0-9]+-[0-9]+$ ]]; then
      seq "${part%-*}" "${part#*-}"
    elif [[ "$part" =~ ^[0-9]+$ ]]; then
      echo "$part"
    else
      echo "s3-env: '$1' is not a list of cores such as 6,7 or 6-7" >&2
      return 1
    fi
  done
}

# The online cores, one per line, from sysfs rather than `nproc`: run-s3.sh calls this with its
# own affinity already narrowed, and a pin that turns SMT off takes the highest-numbered cores
# offline.
online_cpus() {
  expand_cpus "$(cat /sys/devices/system/cpu/online 2> /dev/null || echo "0-$(( $(nproc --all) - 1 ))")"
}

# The online cores that are not the endpoint's, comma-separated; fails when none is left.
bench_cpus() {
  local endpoint online c others=""
  endpoint="$(expand_cpus "$CPUS")"
  online="$(online_cpus)"
  for c in $online; do
    grep -qx "$c" <<< "$endpoint" || others="${others:+$others,}$c"
  done
  if [[ -z "$others" ]]; then
    echo "s3-env: no online core is left for the benchmark besides the endpoint's ($CPUS)" >&2
    return 1
  fi
  echo "$others"
}

# A command prefix rather than a function: a backgrounded function runs in a subshell, and $!
# would name that subshell instead of the server, which `stop` then could not reach.
PIN=()
CPUS=""
if command -v taskset > /dev/null 2>&1; then
  CPUS="${S3_ENV_CPUS:-$(online_cpus | tail -n 2 | paste -sd, -)}"
  expand_cpus "$CPUS" > /dev/null
  PIN=(taskset -c "$CPUS")
fi

# The operating system and CPU as `<os> <arch>`, the os as Toxiproxy's builds name it.
platform() {
  local os arch
  case "$(uname -s)" in
    Linux) os=linux ;;
    Darwin) os=darwin ;;
    *) echo "s3-env: no Toxiproxy or Caddy build for $(uname -s)" >&2; return 1 ;;
  esac
  case "$(uname -m)" in
    x86_64 | amd64) arch=amd64 ;;
    aarch64 | arm64) arch=arm64 ;;
    *) echo "s3-env: no Toxiproxy or Caddy build for $(uname -m)" >&2; return 1 ;;
  esac
  echo "$os $arch"
}

# The SHA-512 of each download: Caddy's from its release's checksums file, Toxiproxy's matching
# the SHA-256 its release publishes, S3Proxy's (whose release publishes none) as first fetched.
S3PROXY_SHA512=2f9eab8874dc055aa9f70ae8fe0c16252a2c39fe2367b1c9c06f04a1f74f04740c211c6ffd04df024c42da8789e1631d9744aababf68fc3af0869227c7c7c618
sha512_of_build() {
  case "$1" in
    toxiproxy-linux-amd64) echo ab4daa7c6b716c9db78f9a5ef7253c83682ecd4d9753b3e73432e6553b3156a7251b21afb169b135287a9e106b608430bfb807f2b74bbe7ae7d29d5b7dd2055d ;;
    toxiproxy-linux-arm64) echo c15a8993f28d9f838ed90759e7d2b0543adcf2c0d8689d7cdf4ed07b2377308db9a754b5a10c901353f6f29ec433ee2ccf3d05b58a74c3d5e4baeb83f21e6903 ;;
    toxiproxy-darwin-amd64) echo 972cad37067f74a62b8e233bdbfe77281d16ad31b6f50c38aa1a6a99c1c11a5e4694c5ae2791ba61ae77f29d58c5eccdf94939bd66a59d19b192349c80991c72 ;;
    toxiproxy-darwin-arm64) echo c85dc512b5554b16aff34998cccce066b38fd3dbe199377d93e5e871b98e644547417393e95cc8c45496bc77d226d3dddb02e870ba5219e240927f4228d89bed ;;
    caddy-linux-amd64) echo 0e85544340290a16ce4bfb76fe7d65e9de1bf3a6e67f5ccfff30b30d27ea4c73e078077b7bf3e58ae60b6b12e44327705287059c775bca5782e8ee85ea7edd75 ;;
    caddy-linux-arm64) echo 9e5e76d7888542924de2c25353ae87c5f77e2a22c5b1198633cae13688922282e05383d142599205c88d8d80eee5e967d291214d7abce4835329a191b20dd6e0 ;;
    caddy-darwin-amd64) echo c36155058098d916a2f3049be3ade6ccb0a1cb0cf3cb50ee8806ea67d5249e567cf053024a5a4d2d50df5ec338c84c52aae1dfb147dfc62cabe1574a36d39282 ;;
    caddy-darwin-arm64) echo 166a8fdd183dc597ebe3a12d71e2e8eb313ab673ae8d3e286cb92bb0078d04233c23347543f7d7e8285b44136416e6718b0d106afe973de8ede4d81b6809c6bb ;;
    *) echo "s3-env: no checksum for $1" >&2; return 1 ;;
  esac
}

# Downloads URL to DEST through DEST.part, which it moves into place only once its SHA-512 is
# SHA512, so that an interrupted or altered download never sits under the final name.
download() {
  local url="$1" dest="$2" expected="$3" actual
  curl -fsSL -o "$dest.part" "$url"
  if command -v sha512sum > /dev/null 2>&1; then
    actual="$(sha512sum "$dest.part" | cut -d' ' -f1)"
  else
    actual="$(shasum -a 512 "$dest.part" | cut -d' ' -f1)"
  fi
  if [[ "$actual" != "$expected" ]]; then
    rm -f "$dest.part"
    echo "s3-env: $url does not have the SHA-512 this script pins" >&2
    return 1
  fi
  mv "$dest.part" "$dest"
}

fetch() {
  local pf os arch caddy_os
  pf="$(platform)"
  read -r os arch <<< "$pf"
  mkdir -p "$DIR" "$DATA/test-bucket"
  if [ ! -f "$DIR/s3proxy-$S3PROXY_VERSION.jar" ]; then
    download "https://github.com/gaul/s3proxy/releases/download/s3proxy-$S3PROXY_VERSION/s3proxy" \
      "$DIR/s3proxy-$S3PROXY_VERSION.jar" "$S3PROXY_SHA512"
  fi
  if [ ! -x "$DIR/caddy-$CADDY_VERSION" ]; then
    caddy_os="$os"
    [[ "$os" == darwin ]] && caddy_os=mac
    download "https://github.com/caddyserver/caddy/releases/download/v$CADDY_VERSION/caddy_${CADDY_VERSION}_${caddy_os}_${arch}.tar.gz" \
      "$DIR/caddy.tar.gz" "$(sha512_of_build "caddy-$os-$arch")"
    tar -xzf "$DIR/caddy.tar.gz" -C "$DIR" caddy
    rm -f "$DIR/caddy.tar.gz"
    mv "$DIR/caddy" "$DIR/caddy-$CADDY_VERSION"
  fi
  if [ ! -x "$DIR/toxiproxy-server-$TOXIPROXY_VERSION" ]; then
    download "https://github.com/Shopify/toxiproxy/releases/download/v$TOXIPROXY_VERSION/toxiproxy-server-$os-$arch" \
      "$DIR/toxiproxy-server-$TOXIPROXY_VERSION" "$(sha512_of_build "toxiproxy-$os-$arch")"
    chmod +x "$DIR/toxiproxy-server-$TOXIPROXY_VERSION"
  fi
}

# Running means both ports are set up and the read port leads to Caddy: an endpoint started
# before the write port existed, one whose start failed part-way, or one an earlier version of
# this script started with S3Proxy behind the read port, does not count.
running() {
  local upstream
  upstream="$(curl -fs "http://127.0.0.1:$TOXI_API_PORT/proxies/s3" 2> /dev/null \
    | python3 -c 'import json, sys; print(json.load(sys.stdin)["upstream"])' 2> /dev/null)" || return 1
  [[ "$upstream" == "127.0.0.1:$CADDY_PORT" ]] \
    && curl -fs "http://127.0.0.1:$TOXI_API_PORT/proxies/s3-write" > /dev/null 2>&1
}

wait_for() {
  for _ in $(seq 1 60); do
    if curl -s -o /dev/null "$1"; then return 0; fi
    sleep 0.5
  done
  echo "s3-env: $1 did not come up" >&2
  return 1
}

start() {
  if running; then
    echo "s3-env: already running"
    return 0
  fi
  # Whatever an earlier, incomplete start left behind, and whatever this one launches if it fails.
  stop
  trap 'stop' EXIT
  fetch
  # Caddy keeps its state under XDG_DATA_HOME and XDG_CONFIG_HOME; point them into DIR, so that
  # nothing lands in the home directory.
  cat > "$DIR/Caddyfile" <<CONF
{
	admin off
	auto_https off
	persist_config off
}
http://127.0.0.1:$CADDY_PORT {
	root * $DATA
	file_server
}
CONF
  XDG_DATA_HOME="$DIR/caddy-home" XDG_CONFIG_HOME="$DIR/caddy-home" "${PIN[@]+"${PIN[@]}"}" \
    "$DIR/caddy-$CADDY_VERSION" run --config "$DIR/Caddyfile" --adapter caddyfile > "$DIR/caddy.log" 2>&1 &
  echo $! > "$DIR/caddy.pid"
  cat > "$DIR/s3proxy-write.conf" <<CONF
s3proxy.endpoint=http://127.0.0.1:$S3PROXY_WRITE_PORT
s3proxy.authorization=aws-v2-or-v4
s3proxy.identity=access
s3proxy.credential=secret
jclouds.provider=transient
CONF
  "${PIN[@]+"${PIN[@]}"}" java -jar "$DIR/s3proxy-$S3PROXY_VERSION.jar" --properties "$DIR/s3proxy-write.conf" > "$DIR/s3proxy-write.log" 2>&1 &
  echo $! > "$DIR/s3proxy-write.pid"
  "${PIN[@]+"${PIN[@]}"}" "$DIR/toxiproxy-server-$TOXIPROXY_VERSION" -host 127.0.0.1 -port "$TOXI_API_PORT" > "$DIR/toxiproxy.log" 2>&1 &
  echo $! > "$DIR/toxiproxy.pid"
  wait_for "http://127.0.0.1:$CADDY_PORT/"
  wait_for "http://127.0.0.1:$S3PROXY_WRITE_PORT/"
  # The in-memory server starts empty; the write benchmark writes into test-bucket.
  curl -fsS -X PUT -o /dev/null --aws-sigv4 "aws:amz:us-east-1:s3" --user access:secret \
    "http://127.0.0.1:$S3PROXY_WRITE_PORT/test-bucket"
  wait_for "http://127.0.0.1:$TOXI_API_PORT/version"
  api="http://127.0.0.1:$TOXI_API_PORT"
  curl -fsS -X POST "$api/proxies" -o /dev/null \
    -d "{\"name\":\"s3\",\"listen\":\"127.0.0.1:$S3_PORT\",\"upstream\":\"127.0.0.1:$CADDY_PORT\"}"
  curl -fsS -X POST "$api/proxies/s3/toxics" -o /dev/null \
    -d "{\"name\":\"latency\",\"type\":\"latency\",\"stream\":\"downstream\",\"attributes\":{\"latency\":$LATENCY_MS,\"jitter\":0}}"
  curl -fsS -X POST "$api/proxies/s3/toxics" -o /dev/null \
    -d "{\"name\":\"bandwidth\",\"type\":\"bandwidth\",\"stream\":\"downstream\",\"attributes\":{\"rate\":$BANDWIDTH_KBPS}}"
  curl -fsS -X POST "$api/proxies" -o /dev/null \
    -d "{\"name\":\"s3-write\",\"listen\":\"127.0.0.1:$S3_WRITE_PORT\",\"upstream\":\"127.0.0.1:$S3PROXY_WRITE_PORT\"}"
  curl -fsS -X POST "$api/proxies/s3-write/toxics" -o /dev/null \
    -d "{\"name\":\"latency\",\"type\":\"latency\",\"stream\":\"downstream\",\"attributes\":{\"latency\":$LATENCY_MS,\"jitter\":0}}"
  curl -fsS -X POST "$api/proxies/s3-write/toxics" -o /dev/null \
    -d "{\"name\":\"bandwidth\",\"type\":\"bandwidth\",\"stream\":\"upstream\",\"attributes\":{\"rate\":$BANDWIDTH_KBPS}}"
  echo "s3-env: http://127.0.0.1:$S3_PORT (latency ${LATENCY_MS} ms, ${BANDWIDTH_KBPS} KB/s per connection, cores ${CPUS:-unpinned})"
  echo "s3-env: writes through http://127.0.0.1:$S3_WRITE_PORT (latency ${LATENCY_MS} ms, ${BANDWIDTH_KBPS} KB/s upload per connection)"
  trap - EXIT
}

# The latency (ms) and bandwidth (KB/s) the running endpoint's toxics apply, read back from
# Toxiproxy rather than taken from the environment, which may differ from the one it was
# started in.
settings() {
  curl -fsS "http://127.0.0.1:$TOXI_API_PORT/proxies/${1:-s3}/toxics" | python3 -c '
import json, sys
toxics = {t["type"]: t["attributes"] for t in json.load(sys.stdin)}
print(toxics["latency"]["latency"], toxics["bandwidth"]["rate"])'
}

# The servers behind the read port (s3) or the write port (s3-write), at the versions this script
# pins, and the number of cores the running server is pinned to, read from that process rather
# than taken from the environment; fails when the server is not running.
describe() {
  local servers pidfile pid cores="unpinned"
  case "${1:-s3}" in
    s3) servers="caddy $CADDY_VERSION"; pidfile="$DIR/caddy.pid" ;;
    s3-write) servers="s3proxy $S3PROXY_VERSION"; pidfile="$DIR/s3proxy-write.pid" ;;
    *) echo "s3-env: no port $1" >&2; return 2 ;;
  esac
  pid="$(cat "$pidfile" 2> /dev/null || true)"
  if [[ -z "$pid" ]] || ! kill -0 "$pid" 2> /dev/null; then
    echo "s3-env: no ${servers% *} is running behind the ${1:-s3} port; run ./s3-env.sh stop, then start" >&2
    return 1
  fi
  if command -v taskset > /dev/null 2>&1; then
    cores="$(expand_cpus "$(taskset -pc "$pid" | sed 's/.*: //')" | wc -l | tr -d ' ') cores"
  fi
  echo "$servers behind toxiproxy $TOXIPROXY_VERSION, $cores"
}

stop() {
  for p in toxiproxy caddy s3proxy s3proxy-write; do
    if [ -f "$DIR/$p.pid" ]; then
      kill "$(cat "$DIR/$p.pid")" 2> /dev/null || true
      rm -f "$DIR/$p.pid"
    fi
  done
}

case "${1:-}" in
  start) start ;;
  stop) stop ;;
  status) if running; then echo running; else echo stopped; fi ;;
  settings) settings "${2:-s3}" ;;
  describe) describe "${2:-s3}" ;;
  cpus) echo "$CPUS" ;;
  bench-cpus) bench_cpus ;;
  *) echo "usage: $0 start | stop | status | settings [s3|s3-write] | describe [s3|s3-write] | cpus | bench-cpus" >&2
     exit 2 ;;
esac
