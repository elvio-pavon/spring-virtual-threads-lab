#!/usr/bin/env bash
# Run one load-test scenario against one thread mode and write results/<timestamp>-<mode>-<scenario>/.
#
# Usage:
#   ./scripts/run-experiment.sh <virtual|platform> <db|http|fanout|fanout-structured|pinning>
#
# Knobs (all optional):
#   VUS                          default 20
#   DURATION                     default 30s (also accepts Nm). Measured window, after warmup.
#   WARMUP                       default 5s. k6 stats and Hikari samples exclude this.
#   DELAY_MS                     default 200
#   FANOUT_N                     default 8
#   HIKARI_MAX_POOL_SIZE         default 10
#   HIKARI_MIN_IDLE              default 2
#   HIKARI_CONNECTION_TIMEOUT_MS default 3000
#   TOMCAT_MAX_THREADS           default 50, except platform+http which defaults to below VUS
#   FANOUT_PLATFORM_POOL_SIZE    default 20
#   PINNING_MODE                 none, synchronized, reentrant-lock, native
#                                default none, or synchronized for the pinning scenario
#   STUB_MAX_CONCURRENT          default 0 (unlimited). Never set automatically.
#   STUB_ACQUIRE_TIMEOUT         default 0ms
#   STUB_TOMCAT_MAX_THREADS      default 50, raised for fan-out when you did not set it
#   STUB_VIRTUAL_THREADS         default false
#   STUB_LATENCY_MS              default 200 (per-request delayMs still overrides)
#   SERVER_PORT                  default 8080
#   DOWNSTREAM_PORT              default 8081
#   DOWNSTREAM_READ_TIMEOUT      default 65s (must stay above max delayMs)
#   EXPECT_HTTP_ERRORS           set to 1 to allow non-200 responses (for example Hikari 503s)
#   JFR                          set to 1 to record jdk.VirtualThreadPinned into the run directory
#   SKIP_BUILD                   set to 1 to reuse the jars
#   K6_BIN                       path to a local k6; otherwise grafana/k6:2.4.0 via Docker
#   K6_IMAGE                     default grafana/k6:2.4.0
#   METRICS_INTERVAL_SECONDS     default 1
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

usage() {
  awk 'NR>1 && /^set -euo pipefail$/ { exit } NR>1 { print }' "$0" >&2
}

if [[ "${1:-}" == "-h" || "${1:-}" == "--help" || $# -ne 2 ]]; then
  usage
  exit 2
fi

MODE="$1"
SCENARIO="$2"

case "$MODE" in
  virtual) PROFILE="virtual" ;;
  platform) PROFILE="platform" ;;
  *)
    echo "Unknown mode: $MODE" >&2
    usage
    exit 2
    ;;
esac

STRATEGY=""
K6_SCRIPT=""
case "$SCENARIO" in
  db) K6_SCRIPT="db.js" ;;
  http) K6_SCRIPT="http.js" ;;
  fanout)
    K6_SCRIPT="fanout.js"
    STRATEGY="executor"
    ;;
  fanout-structured)
    K6_SCRIPT="fanout.js"
    STRATEGY="structured"
    ;;
  pinning) K6_SCRIPT="pinning.js" ;;
  *)
    echo "Unknown scenario: $SCENARIO" >&2
    usage
    exit 2
    ;;
esac

TOMCAT_MAX_THREADS_SET=0
if [[ -n "${TOMCAT_MAX_THREADS+x}" ]]; then
  TOMCAT_MAX_THREADS_SET=1
fi
STUB_TOMCAT_SET=0
if [[ -n "${STUB_TOMCAT_MAX_THREADS+x}" ]]; then
  STUB_TOMCAT_SET=1
fi
STUB_VIRT_SET=0
if [[ -n "${STUB_VIRTUAL_THREADS+x}" ]]; then
  STUB_VIRT_SET=1
fi

export VUS="${VUS:-20}"
export DURATION="${DURATION:-30s}"
export WARMUP="${WARMUP:-5s}"
export DELAY_MS="${DELAY_MS:-200}"
export FANOUT_N="${FANOUT_N:-8}"
export HIKARI_MAX_POOL_SIZE="${HIKARI_MAX_POOL_SIZE:-10}"
export HIKARI_MIN_IDLE="${HIKARI_MIN_IDLE:-2}"
export HIKARI_CONNECTION_TIMEOUT_MS="${HIKARI_CONNECTION_TIMEOUT_MS:-3000}"
export FANOUT_PLATFORM_POOL_SIZE="${FANOUT_PLATFORM_POOL_SIZE:-20}"
export STUB_MAX_CONCURRENT="${STUB_MAX_CONCURRENT:-0}"
export STUB_ACQUIRE_TIMEOUT="${STUB_ACQUIRE_TIMEOUT:-0ms}"
export STUB_LATENCY_MS="${STUB_LATENCY_MS:-200}"
export SERVER_PORT="${SERVER_PORT:-8080}"
export DOWNSTREAM_PORT="${DOWNSTREAM_PORT:-8081}"
export DOWNSTREAM_READ_TIMEOUT="${DOWNSTREAM_READ_TIMEOUT:-65s}"
export EXPECT_HTTP_ERRORS="${EXPECT_HTTP_ERRORS:-0}"
export JFR="${JFR:-0}"
if [[ "$SCENARIO" == "pinning" && -z "${PINNING_MODE:-}" ]]; then
  PINNING_MODE="synchronized"
fi
export PINNING_MODE="${PINNING_MODE:-none}"
export DB_URL="${DB_URL:-jdbc:postgresql://localhost:5432/vtlab}"
export DB_USER="${DB_USER:-vtlab}"
export DB_PASSWORD="${DB_PASSWORD:-vtlab}"
export DOWNSTREAM_BASE_URL="${DOWNSTREAM_BASE_URL:-http://127.0.0.1:${DOWNSTREAM_PORT}}"
K6_IMAGE="${K6_IMAGE:-grafana/k6:2.4.0}"
METRICS_INTERVAL_SECONDS="${METRICS_INTERVAL_SECONDS:-1}"
MAX_DELAY_MS=60000

SATURATION_NOTE=""
if [[ "$MODE" == "platform" && "$SCENARIO" == "http" && "$TOMCAT_MAX_THREADS_SET" == "0" ]]; then
  if (( VUS <= 1 )); then
    TOMCAT_MAX_THREADS=1
  else
    TOMCAT_MAX_THREADS=$(( VUS / 2 ))
    if (( TOMCAT_MAX_THREADS < 1 )); then
      TOMCAT_MAX_THREADS=1
    fi
  fi
  SATURATION_NOTE="platform http default: tomcatMaxThreads=${TOMCAT_MAX_THREADS} is below VUS=${VUS}, so the Tomcat pool can saturate."
  echo "$SATURATION_NOTE"
elif [[ "$MODE" == "platform" && "$SCENARIO" == "http" && "$TOMCAT_MAX_THREADS" -ge "$VUS" ]]; then
  SATURATION_NOTE="WARNING: tomcatMaxThreads=${TOMCAT_MAX_THREADS} is not below VUS=${VUS}. The platform pool may not saturate."
  echo "$SATURATION_NOTE" >&2
elif [[ "$MODE" == "platform" && "$SCENARIO" == "http" ]]; then
  SATURATION_NOTE="platform http: tomcatMaxThreads=${TOMCAT_MAX_THREADS} VUS=${VUS}."
  echo "$SATURATION_NOTE"
fi
export TOMCAT_MAX_THREADS="${TOMCAT_MAX_THREADS:-50}"

export STUB_VIRTUAL_THREADS="${STUB_VIRTUAL_THREADS:-false}"
export STUB_TOMCAT_MAX_THREADS="${STUB_TOMCAT_MAX_THREADS:-50}"

FANOUT_DEMAND=0
if [[ "$SCENARIO" == "fanout" || "$SCENARIO" == "fanout-structured" ]]; then
  if [[ "$MODE" == "virtual" || "$STRATEGY" == "structured" ]]; then
    FANOUT_DEMAND=$(( VUS * FANOUT_N ))
  else
    FANOUT_DEMAND=$FANOUT_PLATFORM_POOL_SIZE
  fi
  if [[ "${STUB_VIRTUAL_THREADS}" != "true" && "$STUB_TOMCAT_MAX_THREADS" -lt "$FANOUT_DEMAND" ]]; then
    if [[ "$STUB_TOMCAT_SET" == "0" && "$STUB_VIRT_SET" == "0" ]]; then
      STUB_TOMCAT_MAX_THREADS=$FANOUT_DEMAND
      echo "Stub Tomcat pool raised to ${STUB_TOMCAT_MAX_THREADS} to cover fan-out demand ${FANOUT_DEMAND}. STUB_MAX_CONCURRENT stays ${STUB_MAX_CONCURRENT}."
    else
      echo "WARNING: stub Tomcat max ${STUB_TOMCAT_MAX_THREADS} is below fan-out demand ${FANOUT_DEMAND}. Leave it only if the stub cap is what you are measuring." >&2
    fi
  fi
fi
export STUB_TOMCAT_MAX_THREADS

duration_seconds() {
  local value="$1"
  if [[ "$value" =~ ^([0-9]+)s$ ]]; then
    echo "${BASH_REMATCH[1]}"
  elif [[ "$value" =~ ^([0-9]+)m$ ]]; then
    echo $((BASH_REMATCH[1] * 60))
  elif [[ "$value" =~ ^[0-9]+$ ]]; then
    echo "$value"
  else
    echo "Duration must look like 30s or 2m, got: $value" >&2
    exit 2
  fi
}

port_in_use() {
  local port="$1"
  (echo >/dev/tcp/127.0.0.1/"$port") >/dev/null 2>&1
}

stop_pid() {
  local pid="${1:-}"
  if [[ -z "$pid" ]]; then
    return 0
  fi
  if ! kill -0 "$pid" >/dev/null 2>&1; then
    return 0
  fi
  kill "$pid" >/dev/null 2>&1 || true
  local _
  for _ in $(seq 1 40); do
    if ! kill -0 "$pid" >/dev/null 2>&1; then
      return 0
    fi
    sleep 0.25
  done
  kill -9 "$pid" >/dev/null 2>&1 || true
}

for tool in java curl python3 docker; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "Required command not found: $tool" >&2
    exit 1
  fi
done
if ! docker compose version >/dev/null 2>&1; then
  echo "docker compose is required (Compose v2 plugin)." >&2
  exit 1
fi

JAVA_SPEC="$(java -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.specification.version/ {print $2; exit}')"
if [[ "$JAVA_SPEC" != "25" ]]; then
  echo "JDK 25 is required (java.specification.version=${JAVA_SPEC:-unknown}). Set JAVA_HOME." >&2
  exit 1
fi

if port_in_use "$SERVER_PORT"; then
  echo "Port ${SERVER_PORT} is already in use. Refusing to treat that listener as the service this script starts." >&2
  exit 1
fi
if port_in_use "$DOWNSTREAM_PORT"; then
  echo "Port ${DOWNSTREAM_PORT} is already in use. Refusing to treat that listener as the downstream stub this script starts." >&2
  exit 1
fi

WARMUP_SECONDS="$(duration_seconds "$WARMUP")"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT="$ROOT/results/${STAMP}-${MODE}-${SCENARIO}"
mkdir -p "$OUT"

SERVICE_PID=""
DOWNSTREAM_PID=""
K6_PID=""
SNAPSHOT_PID=""
TAIL_PID=""

cleanup() {
  stop_pid "${SNAPSHOT_PID}"
  stop_pid "${TAIL_PID}"
  stop_pid "${K6_PID}"
  stop_pid "${DOWNSTREAM_PID}"
  stop_pid "${SERVICE_PID}"
}
trap cleanup EXIT

echo "Starting Postgres"
docker compose up -d
for _ in $(seq 1 60); do
  if docker compose exec -T postgres pg_isready -U vtlab -d vtlab >/dev/null 2>&1; then
    break
  fi
  sleep 1
done
if ! docker compose exec -T postgres pg_isready -U vtlab -d vtlab >/dev/null 2>&1; then
  echo "Postgres did not become ready" >&2
  exit 1
fi

if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  echo "Packaging service and downstream"
  ./mvnw -B -pl service,downstream -am -DskipTests package
fi

echo "Starting downstream on port ${DOWNSTREAM_PORT} (virtualThreads=${STUB_VIRTUAL_THREADS}, tomcatMax=${STUB_TOMCAT_MAX_THREADS}, maxConcurrent=${STUB_MAX_CONCURRENT})"
SERVER_PORT="$DOWNSTREAM_PORT" \
  java -jar downstream/target/vtlab-downstream.jar \
  >"$OUT/downstream.log" 2>&1 &
DOWNSTREAM_PID=$!

JAVA_ARGS=(--enable-preview --enable-native-access=ALL-UNNAMED)
if [[ "$JFR" == "1" ]]; then
  JAVA_ARGS+=("-XX:StartFlightRecording=filename=${OUT}/pinning.jfr,dumponexit=true,settings=${ROOT}/jfr/virtual-thread-pinned.jfc")
fi

echo "Starting service on port ${SERVER_PORT} (profile ${PROFILE}, pinning ${PINNING_MODE}, jfr ${JFR})"
SERVER_PORT="$SERVER_PORT" \
  java "${JAVA_ARGS[@]}" \
  -jar service/target/vtlab-service.jar \
  --spring.profiles.active="$PROFILE" \
  >"$OUT/service.log" 2>&1 &
SERVICE_PID=$!

wait_http() {
  local url="$1"
  local name="$2"
  local attempt
  for attempt in $(seq 1 90); do
    if curl -fsS "$url" >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  echo "Timed out waiting for ${name} at ${url}" >&2
  return 1
}

if ! wait_http "http://127.0.0.1:${DOWNSTREAM_PORT}/actuator/health" downstream; then
  tail -n 80 "$OUT/downstream.log" >&2 || true
  exit 1
fi
if ! wait_http "http://127.0.0.1:${SERVER_PORT}/actuator/health" service; then
  tail -n 80 "$OUT/service.log" >&2 || true
  exit 1
fi

export MODE SCENARIO STRATEGY
touch "$OUT/k6.log"
set +e
if [[ -n "${K6_BIN:-}" ]]; then
  BASE_URL="http://127.0.0.1:${SERVER_PORT}" \
    "$K6_BIN" run \
    --summary-export "$OUT/k6-summary.json" \
    "$ROOT/load/k6/$K6_SCRIPT" \
    >"$OUT/k6.log" 2>&1 &
else
  docker run --rm --network host \
    --user "$(id -u):$(id -g)" \
    -v "$ROOT/load/k6:/scripts:ro" \
    -v "$OUT:/out" \
    -e BASE_URL="http://127.0.0.1:${SERVER_PORT}" \
    -e VUS -e DURATION -e DELAY_MS -e FANOUT_N -e STRATEGY -e MODE -e SCENARIO \
    -e PINNING_MODE -e WARMUP -e EXPECT_HTTP_ERRORS \
    "$K6_IMAGE" run --summary-export /out/k6-summary.json "/scripts/$K6_SCRIPT" \
    >"$OUT/k6.log" 2>&1 &
fi
K6_PID=$!
set -e
if (true >/dev/tty) >/dev/null 2>&1; then
  tail -n +1 -f "$OUT/k6.log" --pid "$K6_PID" >/dev/tty &
  TAIL_PID=$!
fi

echo "Waiting for the k6 measure scenario (warmup ${WARMUP})"
MEASURE_START=""
for _ in $(seq 1 $((WARMUP_SECONDS + 90))); do
  if grep -q 'MEASURE_START ' "$OUT/k6.log"; then
    MEASURE_START="$(grep -oE 'MEASURE_START [0-9]+' "$OUT/k6.log" | head -1 | awk '{print $2}')"
    break
  fi
  if ! kill -0 "$K6_PID" >/dev/null 2>&1; then
    break
  fi
  sleep 1
done
if [[ -z "$MEASURE_START" ]]; then
  echo "k6 never reached the measure scenario. See $OUT/k6.log" >&2
  tail -n 40 "$OUT/k6.log" >&2 || true
  wait "$K6_PID" || true
  exit 1
fi

echo "Sampling Hikari metrics from the measure window"
python3 "$ROOT/scripts/snapshot_metrics.py" \
  --url "http://127.0.0.1:${SERVER_PORT}/actuator/prometheus" \
  --output "$OUT/metrics.csv" \
  --interval-seconds "$METRICS_INTERVAL_SECONDS" \
  >"$OUT/snapshot.log" 2>&1 &
SNAPSHOT_PID=$!

set +e
wait "$K6_PID"
K6_STATUS=$?
set -e
K6_PID=""
MEASURE_END="$(date +%s%3N)"
stop_pid "$SNAPSHOT_PID"
SNAPSHOT_PID=""
stop_pid "$TAIL_PID"
TAIL_PID=""

curl -fsS "http://127.0.0.1:${SERVER_PORT}/actuator/prometheus" >"$OUT/prometheus-last.txt" || true

if [[ "$JFR" == "1" ]]; then
  echo "Stopping the service so dumponexit writes ${OUT}/pinning.jfr"
  stop_pid "$SERVICE_PID"
  SERVICE_PID=""
  if [[ ! -s "$OUT/pinning.jfr" ]]; then
    echo "JFR recording was not written to $OUT/pinning.jfr" >&2
    exit 1
  fi
fi

MODE="$MODE" \
  SCENARIO="$SCENARIO" \
  PROFILE="$PROFILE" \
  VUS="$VUS" \
  DURATION="$DURATION" \
  WARMUP="$WARMUP" \
  DELAY_MS="$DELAY_MS" \
  FANOUT_N="$FANOUT_N" \
  STRATEGY="${STRATEGY:-}" \
  HIKARI_MAX_POOL_SIZE="$HIKARI_MAX_POOL_SIZE" \
  HIKARI_CONNECTION_TIMEOUT_MS="$HIKARI_CONNECTION_TIMEOUT_MS" \
  TOMCAT_MAX_THREADS="$TOMCAT_MAX_THREADS" \
  FANOUT_PLATFORM_POOL_SIZE="$FANOUT_PLATFORM_POOL_SIZE" \
  PINNING_MODE="$PINNING_MODE" \
  STUB_MAX_CONCURRENT="$STUB_MAX_CONCURRENT" \
  STUB_TOMCAT_MAX_THREADS="$STUB_TOMCAT_MAX_THREADS" \
  STUB_VIRTUAL_THREADS="$STUB_VIRTUAL_THREADS" \
  FANOUT_DEMAND="$FANOUT_DEMAND" \
  DOWNSTREAM_READ_TIMEOUT="$DOWNSTREAM_READ_TIMEOUT" \
  MAX_DELAY_MS="$MAX_DELAY_MS" \
  SATURATION_NOTE="$SATURATION_NOTE" \
  MEASURE_START="$MEASURE_START" \
  MEASURE_END="$MEASURE_END" \
  K6_STATUS="$K6_STATUS" \
  OUT="$OUT" \
  python3 - <<'PY'
import json
import os
from pathlib import Path

document = {
    "mode": os.environ["MODE"],
    "scenario": os.environ["SCENARIO"],
    "profile": os.environ["PROFILE"],
    "vus": os.environ["VUS"],
    "duration": os.environ["DURATION"],
    "warmup": os.environ["WARMUP"],
    "delayMs": os.environ["DELAY_MS"],
    "fanoutN": os.environ["FANOUT_N"],
    "strategy": os.environ.get("STRATEGY") or None,
    "hikariMaxPoolSize": os.environ["HIKARI_MAX_POOL_SIZE"],
    "hikariConnectionTimeoutMs": os.environ["HIKARI_CONNECTION_TIMEOUT_MS"],
    "tomcatMaxThreads": os.environ["TOMCAT_MAX_THREADS"],
    "fanoutPlatformPoolSize": os.environ["FANOUT_PLATFORM_POOL_SIZE"],
    "pinningMode": os.environ["PINNING_MODE"],
    "stubMaxConcurrent": os.environ["STUB_MAX_CONCURRENT"],
    "stubTomcatMaxThreads": os.environ["STUB_TOMCAT_MAX_THREADS"],
    "stubVirtualThreads": os.environ["STUB_VIRTUAL_THREADS"],
    "fanoutDemand": int(os.environ["FANOUT_DEMAND"]),
    "downstreamReadTimeout": os.environ["DOWNSTREAM_READ_TIMEOUT"],
    "maxDelayMs": int(os.environ["MAX_DELAY_MS"]),
    "saturationNote": os.environ.get("SATURATION_NOTE") or "",
    "measureStartMs": int(os.environ["MEASURE_START"]),
    "measureEndMs": int(os.environ["MEASURE_END"]),
    "k6Status": int(os.environ["K6_STATUS"]),
}
Path(os.environ["OUT"], "metadata.json").write_text(json.dumps(document, indent=2) + "\n", encoding="utf-8")
PY

set +e
python3 "$ROOT/scripts/write_run_summary.py" "$OUT"
SUMMARY_STATUS=$?
set -e
echo "Wrote $OUT/summary.md"
if [[ "$K6_STATUS" -ne 0 ]]; then
  echo "k6 exited ${K6_STATUS}. See $OUT/k6.log" >&2
  exit "$K6_STATUS"
fi
if [[ "$SUMMARY_STATUS" -ne 0 ]]; then
  echo "Run summary rejected the metrics window. See $OUT/summary.md" >&2
  exit "$SUMMARY_STATUS"
fi
