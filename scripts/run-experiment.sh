#!/usr/bin/env bash
# Run one load-test scenario against one thread mode and write results/<timestamp>-<mode>-<scenario>/.
#
# Usage:
#   ./scripts/run-experiment.sh <virtual|platform> <db|http|fanout|fanout-structured|pinning>
#
# Knobs (all optional):
#   VUS                         default 20
#   DURATION                    default 30s (also accepts Nm)
#   DELAY_MS                    default 200
#   FANOUT_N                    default 8
#   HIKARI_MAX_POOL_SIZE        default 10
#   HIKARI_MIN_IDLE             default 2
#   HIKARI_CONNECTION_TIMEOUT_MS default 3000
#   TOMCAT_MAX_THREADS          default 50
#   FANOUT_PLATFORM_POOL_SIZE   default 20
#   PINNING_MODE                none, synchronized, reentrant-lock, native
#                               default none, or synchronized for the pinning scenario
#   STUB_MAX_CONCURRENT         default 0 (unlimited)
#   STUB_ACQUIRE_TIMEOUT        default 0ms
#   STUB_TOMCAT_MAX_THREADS     default 50
#   STUB_VIRTUAL_THREADS        default false
#   STUB_LATENCY_MS             default 200 (per-request delayMs still overrides)
#   SERVER_PORT                 default 8080
#   DOWNSTREAM_PORT             default 8081
#   SKIP_BUILD                  set to 1 to reuse the jars
#   K6_BIN                      path to a local k6; otherwise grafana/k6:2.4.0 via Docker
#   K6_IMAGE                    default grafana/k6:2.4.0
#   METRICS_INTERVAL_SECONDS    default 1
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

usage() {
  sed -n '2,29p' "$0" >&2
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

export VUS="${VUS:-20}"
export DURATION="${DURATION:-30s}"
export DELAY_MS="${DELAY_MS:-200}"
export FANOUT_N="${FANOUT_N:-8}"
export HIKARI_MAX_POOL_SIZE="${HIKARI_MAX_POOL_SIZE:-10}"
export HIKARI_MIN_IDLE="${HIKARI_MIN_IDLE:-2}"
export HIKARI_CONNECTION_TIMEOUT_MS="${HIKARI_CONNECTION_TIMEOUT_MS:-3000}"
export TOMCAT_MAX_THREADS="${TOMCAT_MAX_THREADS:-50}"
export FANOUT_PLATFORM_POOL_SIZE="${FANOUT_PLATFORM_POOL_SIZE:-20}"
export STUB_MAX_CONCURRENT="${STUB_MAX_CONCURRENT:-0}"
export STUB_ACQUIRE_TIMEOUT="${STUB_ACQUIRE_TIMEOUT:-0ms}"
export STUB_TOMCAT_MAX_THREADS="${STUB_TOMCAT_MAX_THREADS:-50}"
export STUB_VIRTUAL_THREADS="${STUB_VIRTUAL_THREADS:-false}"
export STUB_LATENCY_MS="${STUB_LATENCY_MS:-200}"
export SERVER_PORT="${SERVER_PORT:-8080}"
export DOWNSTREAM_PORT="${DOWNSTREAM_PORT:-8081}"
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

duration_seconds() {
  local value="$1"
  if [[ "$value" =~ ^([0-9]+)s$ ]]; then
    echo "${BASH_REMATCH[1]}"
  elif [[ "$value" =~ ^([0-9]+)m$ ]]; then
    echo $((BASH_REMATCH[1] * 60))
  elif [[ "$value" =~ ^[0-9]+$ ]]; then
    echo "$value"
  else
    echo "DURATION must look like 30s or 2m, got: $value" >&2
    exit 2
  fi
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

LOAD_SECONDS="$(duration_seconds "$DURATION")"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT="$ROOT/results/${STAMP}-${MODE}-${SCENARIO}"
mkdir -p "$OUT"

PIDS=()
cleanup() {
  local pid
  for pid in "${PIDS[@]+"${PIDS[@]}"}"; do
    kill "$pid" >/dev/null 2>&1 || true
  done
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

echo "Starting downstream on port ${DOWNSTREAM_PORT}"
SERVER_PORT="$DOWNSTREAM_PORT" \
  java -jar downstream/target/vtlab-downstream.jar \
  >"$OUT/downstream.log" 2>&1 &
PIDS+=("$!")

echo "Starting service on port ${SERVER_PORT} (profile ${PROFILE}, pinning ${PINNING_MODE})"
SERVER_PORT="$SERVER_PORT" \
  java --enable-preview --enable-native-access=ALL-UNNAMED \
  -jar service/target/vtlab-service.jar \
  --spring.profiles.active="$PROFILE" \
  >"$OUT/service.log" 2>&1 &
PIDS+=("$!")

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
  echo "---- ${name} log (tail) ----" >&2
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

HOST_BASE="http://127.0.0.1:${SERVER_PORT}"
K6_BASE="$HOST_BASE"
if [[ -z "${K6_BIN:-}" ]]; then
  K6_BASE="http://host.docker.internal:${SERVER_PORT}"
fi

echo "Sampling ${HOST_BASE}/actuator/prometheus for $((LOAD_SECONDS + 5))s"
python3 "$ROOT/scripts/snapshot_metrics.py" \
  --url "${HOST_BASE}/actuator/prometheus" \
  --output "$OUT/metrics.csv" \
  --duration-seconds "$((LOAD_SECONDS + 5))" \
  --interval-seconds "$METRICS_INTERVAL_SECONDS" \
  >"$OUT/snapshot.log" 2>&1 &
PIDS+=("$!")
SNAPSHOT_PID="${PIDS[${#PIDS[@]}-1]}"

export MODE SCENARIO STRATEGY
K6_STATUS=0
set +e
if [[ -n "${K6_BIN:-}" ]]; then
  BASE_URL="$K6_BASE" "$K6_BIN" run \
    --summary-export "$OUT/k6-summary.json" \
    "$ROOT/load/k6/$K6_SCRIPT" \
    2>&1 | tee "$OUT/k6.log"
  K6_STATUS=${PIPESTATUS[0]}
else
  docker run --rm \
    --add-host=host.docker.internal:host-gateway \
    --user "$(id -u):$(id -g)" \
    -v "$ROOT/load/k6:/scripts:ro" \
    -v "$OUT:/out" \
    -e BASE_URL="$K6_BASE" \
    -e VUS -e DURATION -e DELAY_MS -e FANOUT_N -e STRATEGY -e MODE -e SCENARIO \
    "$K6_IMAGE" run --summary-export /out/k6-summary.json "/scripts/$K6_SCRIPT" \
    2>&1 | tee "$OUT/k6.log"
  K6_STATUS=${PIPESTATUS[0]}
fi
set -e

if kill -0 "$SNAPSHOT_PID" >/dev/null 2>&1; then
  # Let an in-flight scrape finish, then stop. Rows already written are flushed.
  sleep 1
  kill "$SNAPSHOT_PID" >/dev/null 2>&1 || true
  wait "$SNAPSHOT_PID" >/dev/null 2>&1 || true
fi

curl -fsS "${HOST_BASE}/actuator/prometheus" >"$OUT/prometheus-last.txt" || true

MODE="$MODE" \
  SCENARIO="$SCENARIO" \
  PROFILE="$PROFILE" \
  VUS="$VUS" \
  DURATION="$DURATION" \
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
    "k6Status": int(os.environ["K6_STATUS"]),
}
Path(os.environ["OUT"], "metadata.json").write_text(json.dumps(document, indent=2) + "\n", encoding="utf-8")
PY

python3 "$ROOT/scripts/write_run_summary.py" "$OUT"
echo "Wrote $OUT/summary.md"
if [[ "$K6_STATUS" -ne 0 ]]; then
  echo "k6 exited ${K6_STATUS}. See $OUT/k6.log" >&2
fi
exit "$K6_STATUS"
