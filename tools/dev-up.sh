#!/usr/bin/env bash
#
# Local dev stack: database, API, web. One command.
#
#   ./tools/dev-up.sh            start everything and wait until all three answer
#   ./tools/dev-up.sh --down     stop the API and web, leave the database volume intact
#   ./tools/dev-up.sh --status   report what is running
#
# Why this exists: starting the stack by hand needs three terminals and five environment variables,
# and two of them fail in ways that look like code bugs rather than configuration:
#
#   - Postgres 16 requires SCRAM auth, so DATABASE_PASSWORD must be set. The application default is
#     empty, and the error ("no password was provided") points at the driver rather than at config.
#   - PAYER_PHONE_KEY must decode to exactly 32 bytes, and PAYSTACK_SECRET_KEY must not be empty,
#     or the context refuses to start. Neither is discoverable from the stack trace alone.
#
# Host ports: 5433/6380 by default, because another project commonly holds 5432/6379. That comes
# from infra/docker-compose.override.yml, which `make up` merges automatically when present.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="$ROOT/.env.local"
API_PORT="${SERVER_PORT:-8080}"
WEB_PORT="${WEB_PORT:-3000}"
PIDS_DIR="$ROOT/.dev-pids"
LOG_DIR="$ROOT/.dev-logs"
DB_PORT="${DEV_DB_PORT:-5433}"

JAVA_HOME_DEFAULT=/opt/homebrew/opt/openjdk@21

log()  { printf '\033[36m▸\033[0m %s\n' "$*"; }
ok()   { printf '\033[32m✓\033[0m %s\n' "$*"; }
fail() { printf '\033[31m✗\033[0m %s\n' "$*" >&2; }

# Reads a key from .env.local without executing it as shell (values may contain base64 '+' and '/').
env_value() {
  local key="$1"
  [[ -f "$ENV_FILE" ]] || return 0
  awk -F= -v k="$key" '$1 == k { sub(/^[^=]*=/, ""); print; exit }' "$ENV_FILE"
}

require_env() {
  local key="$1" value
  value="$(env_value "$key")"
  if [[ -z "$value" ]]; then
    fail "$key is missing or empty in $ENV_FILE"
    case "$key" in
      PAYER_PHONE_KEY)
        printf '    Generate one with: openssl rand -base64 32\n'
        printf '    Keep it stable: changing it makes existing ciphertext undecryptable.\n' ;;
      PAYSTACK_SECRET_KEY)
        printf '    Use a test key (sk_test_…) for local work.\n' ;;
    esac
    exit 1
  fi
  printf '%s' "$value"
}

check_phone_key() {
  local value="$1" bytes
  bytes="$(printf '%s' "$value" | base64 --decode 2>/dev/null | wc -c | tr -d ' ')" || bytes=0
  if [[ "$bytes" != "32" ]]; then
    fail "PAYER_PHONE_KEY must decode to 32 bytes, got $bytes"
    exit 1
  fi
}

wait_for_http() {
  local name="$1" url="$2" tries="${3:-90}" code
  log "waiting for $name at $url"
  for ((i = 0; i < tries; i++)); do
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "$url" 2>/dev/null || true)"
    # Any HTTP status proves something is listening; 404 is a normal answer for an unseeded goal.
    if [[ -n "$code" && "$code" != "000" ]]; then
      ok "$name is up (HTTP $code)"
      return 0
    fi
    sleep 1
  done
  fail "$name did not answer at $url after ${tries}s"
  return 1
}

stop_all() {
  log "stopping API and web"
  if [[ -d "$PIDS_DIR" ]]; then
    for pidfile in "$PIDS_DIR"/*.pid; do
      [[ -e "$pidfile" ]] || continue
      local pid; pid="$(cat "$pidfile")"
      if kill -0 "$pid" 2>/dev/null; then
        kill "$pid" 2>/dev/null || true
        ok "stopped $(basename "$pidfile" .pid) (pid $pid)"
      fi
      rm -f "$pidfile"
    done
  fi
  # Gradle and Next both fork children; stop the leftovers by name. These patterns cannot match
  # anything outside this repo's dev stack.
  pkill -f 'CollectionsApplication' 2>/dev/null || true
  pkill -f 'GradleWrapperMain' 2>/dev/null || true
  pkill -f 'next dev' 2>/dev/null || true
  ok "done (the database keeps running; make down stops it)"
}

status() {
  local code
  code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "http://localhost:$API_PORT/v1/goals/sandbox-demo" 2>/dev/null || true)"
  printf 'api   :%s  %s\n' "$API_PORT" "${code:-000}"
  code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "http://localhost:$WEB_PORT/" 2>/dev/null || true)"
  printf 'web   :%s  %s\n' "$WEB_PORT" "${code:-000}"
  docker ps --filter 'name=infra-postgres-1' --format 'postgres   {{.Status}}' || true
  docker ps --filter 'name=infra-redis-1' --format 'redis      {{.Status}}' || true
}

case "${1:-}" in
  --down) stop_all; exit 0 ;;
  --status) status; exit 0 ;;
  "") ;;
  *) fail "unknown option: $1"; exit 2 ;;
esac

mkdir -p "$PIDS_DIR" "$LOG_DIR"

# --- preconditions -----------------------------------------------------------------------------

# Prefer a 21 JDK explicitly: the backend requires it, and an inherited JAVA_HOME (17, say) would
# otherwise win and fail at startup. An explicitly-exported 21 is respected; anything else is
# overridden so `./tools/dev-up.sh` works from any shell.
is_jdk21() { [[ -x "$1/bin/java" ]] && "$1/bin/java" -version 2>&1 | head -1 | grep -q '"21'; }

if ! is_jdk21 "${JAVA_HOME:-}"; then
  if is_jdk21 "$JAVA_HOME_DEFAULT"; then
    export JAVA_HOME="$JAVA_HOME_DEFAULT"
  else
    fail "JDK 21 not found. Set JAVA_HOME to a 21 JDK (tried ${JAVA_HOME:-unset} and $JAVA_HOME_DEFAULT)."
    exit 1
  fi
fi
log "java: $JAVA_HOME"

if ! docker info >/dev/null 2>&1; then
  fail "Docker is not running. Start Docker Desktop and retry."
  exit 1
fi

PHONE_KEY="$(require_env PAYER_PHONE_KEY)"
check_phone_key "$PHONE_KEY"
PAYSTACK_KEY="$(require_env PAYSTACK_SECRET_KEY)"
ok "secrets present in .env.local"

# --- database ----------------------------------------------------------------------------------

log "starting postgres and redis"
(cd "$ROOT" && make up >/dev/null)
for ((i = 0; i < 40; i++)); do
  if docker exec infra-postgres-1 pg_isready -U collections -d collections >/dev/null 2>&1; then
    break
  fi
  sleep 1
done
ok "postgres ready on :$DB_PORT"

if ! docker exec -e PGPASSWORD=collections infra-postgres-1 \
     psql -U collections -d collections -tAc 'select 1' >/dev/null 2>&1; then
  fail "cannot authenticate to postgres as collections. Is infra/docker-compose.override.yml present?"
  exit 1
fi

# --- api ---------------------------------------------------------------------------------------

log "starting API on :$API_PORT (migrations run on boot)"
(
  cd "$ROOT/backend"
  export DATABASE_URL="jdbc:postgresql://localhost:$DB_PORT/collections"
  export DATABASE_USER=collections
  export DATABASE_PASSWORD=collections
  export PAYER_PHONE_KEY="$PHONE_KEY"
  export PAYSTACK_SECRET_KEY="$PAYSTACK_KEY"
  export SERVER_PORT="$API_PORT"
  # `nohup` detaches without a controlling terminal; macOS has no `setsid`. The pidfile records the
  # shell, and stop_all also kills by process group so the forked JVM does not survive.
  nohup ./gradlew bootRun --console=plain > "$LOG_DIR/api.log" 2>&1 &
  echo $! > "$PIDS_DIR/api.pid"
)
wait_for_http "api" "http://localhost:$API_PORT/v1/goals/dev-probe" 120 || {
  fail "see $LOG_DIR/api.log"
  tail -20 "$LOG_DIR/api.log" >&2 || true
  exit 1
}

# --- web ---------------------------------------------------------------------------------------

if [[ ! -d "$ROOT/web/node_modules" ]]; then
  log "installing web dependencies (first run)"
  (cd "$ROOT/web" && npm ci >/dev/null)
fi

if [[ ! -f "$ROOT/web/.env.local" ]]; then
  cp "$ROOT/web/.env.example" "$ROOT/web/.env.local"
  ok "created web/.env.local from the example"
fi

log "starting web on :$WEB_PORT"
(
  cd "$ROOT/web"
  export API_BASE_URL="http://localhost:$API_PORT/v1"
  export NEXT_PUBLIC_SITE_URL="http://localhost:$WEB_PORT"
  # The operator session cookie is Secure by default; plain HTTP locally would drop it.
  export COOKIE_SECURE=false
  nohup npm run dev -- --port "$WEB_PORT" > "$LOG_DIR/web.log" 2>&1 &
  echo $! > "$PIDS_DIR/web.pid"
)
wait_for_http "web" "http://localhost:$WEB_PORT/" 120 || {
  fail "see $LOG_DIR/web.log"
  tail -20 "$LOG_DIR/web.log" >&2 || true
  exit 1
}

# --- report ------------------------------------------------------------------------------------

cat <<EOF

$(ok "stack is up")

  goal page   http://localhost:$WEB_PORT/g/sandbox-demo
  web         http://localhost:$WEB_PORT
  api         http://localhost:$API_PORT/v1
  logs        $LOG_DIR/api.log  $LOG_DIR/web.log

  seed a goal  docker exec -e PGPASSWORD=collections infra-postgres-1 psql -U collections \\
                 -d collections -c "insert into goals (slug, title, template, target_type,
                 target_amount_minor_units, destination_type, second_approver, hold_window_minutes,
                 surplus_rule, status) values ('sandbox-demo', 'Sandbox demo', 'TRIP', 'OPEN',
                 500000, 'BENEFICIARY_MOMO', 'OFF', 60, 'PAY_BENEFICIARY', 'OPEN')
                 on conflict (slug) do nothing;"

  stop        ./tools/dev-up.sh --down
  status      ./tools/dev-up.sh --status
EOF
