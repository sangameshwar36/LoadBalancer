#!/bin/sh
# SmartLB-AI: start the whole stack locally with one command.
#
#   scripts/start-local.sh                       # ml-engine :8000, gateway :8080, dashboard :5173
#   scripts/start-local.sh --with-demo-backends  # ...plus the 5 sample college servers on :9001-9005
#
# Without --with-demo-backends the gateway uses whatever is already listening on 9001-9005.
# PIDs go to .pids/, logs to .logs/. Stop everything with scripts/stop-local.sh.
#
# Environment overrides: GATEWAY_STARTUP_TIMEOUT (seconds, default 240), SKIP_GATEWAY_BUILD=1 (reuse the jar),
# plus any backend-gateway variable from the README (JWT_SECRET, ML_ENGINE_URL, ...), passed through as is.
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
PID_DIR="$ROOT/.pids"
LOG_DIR="$ROOT/.logs"
WITH_DEMO=0

usage() {
    sed -n '2,11p' "$0" | sed 's/^# \{0,1\}//'
}

for arg in "$@"; do
    case "$arg" in
        --with-demo-backends) WITH_DEMO=1 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "Unknown option: $arg" >&2; usage >&2; exit 2 ;;
    esac
done

say()  { printf '\033[1;34m==>\033[0m %s\n' "$*"; }
ok()   { printf '\033[1;32m ok\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m !!\033[0m %s\n' "$*" >&2; }
die()  { printf '\033[1;31mERR\033[0m %s\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- prerequisites
say "Checking prerequisites"

# macOS: prefer JDK 21 when it is installed, whatever the default java is.
if [ -x /usr/libexec/java_home ] && JDK21=$(/usr/libexec/java_home -v 21 2>/dev/null); then
    JAVA_HOME=$JDK21
    export JAVA_HOME
    PATH="$JAVA_HOME/bin:$PATH"
    export PATH
    ok "Using JDK 21 at $JAVA_HOME"
fi

for cmd in java mvn python3 node npm; do
    command -v "$cmd" >/dev/null 2>&1 || die "'$cmd' not found on PATH. Install it and try again (see README Quick Start)."
done

JAVA_MAJOR=$(java -version 2>&1 | sed -n 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n 1)
[ -n "$JAVA_MAJOR" ] && [ "$JAVA_MAJOR" -ge 17 ] || die "backend-gateway needs JDK 17+ (found: ${JAVA_MAJOR:-unknown})."
python3 -c 'import sys; sys.exit(0 if sys.version_info >= (3, 11) else 1)' \
    || die "ml-engine needs Python 3.11+ (found: $(python3 --version 2>&1))."
NODE_OK=$(node -e 'const [a,b]=process.versions.node.split(".").map(Number); console.log(a>=23||(a===22&&b>=12)||(a===20&&b>=19)?1:0)')
[ "$NODE_OK" = 1 ] || die "The dashboard needs Node.js 20.19+ or 22.12+ (found: $(node -v))."
ok "java $JAVA_MAJOR, $(mvn -v 2>/dev/null | head -n 1 | cut -d' ' -f1-3), $(python3 --version), node $(node -v)"

# ---------------------------------------------------------------- helpers
mkdir -p "$PID_DIR" "$LOG_DIR"

is_running() {  # is_running <name>: the tracked process is alive
    [ -f "$PID_DIR/$1.pid" ] || return 1
    pid=$(head -n 1 "$PID_DIR/$1.pid")
    [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null
}

port_in_use() {  # port_in_use <port>
    python3 - "$1" <<'EOF'
import socket, sys
s = socket.socket()
s.settimeout(0.5)
sys.exit(0 if s.connect_ex(("127.0.0.1", int(sys.argv[1]))) == 0 else 1)
EOF
}

http_ok() {  # http_ok <url>: 2xx within 2 s
    python3 - "$1" <<'EOF'
import sys, urllib.request
try:
    with urllib.request.urlopen(sys.argv[1], timeout=2) as r:
        sys.exit(0 if 200 <= r.status < 300 else 1)
except Exception:
    sys.exit(1)
EOF
}

# start <name> <workdir> <marker> <command...>: runs the command in the background, logs to .logs/<name>.log.
# The pid file holds the PID and, on line 2, a marker that stop-local.sh checks before killing (PID reuse guard).
start() {
    name=$1 dir=$2 marker=$3
    shift 3
    log="$LOG_DIR/$name.log"
    : > "$log"
    (cd "$dir" && exec nohup "$@" >>"$log" 2>&1 </dev/null) &
    printf '%s\n%s\n' "$!" "$marker" > "$PID_DIR/$name.pid"
    ok "$name started (pid $!, log .logs/$name.log)"
}

FAILED=1
on_exit() {
    if [ "$FAILED" = 1 ]; then
        warn "Startup failed; stopping what was started."
        "$ROOT/scripts/stop-local.sh" >/dev/null 2>&1 || true
    fi
}

wait_for() {  # wait_for <name> <url> <timeout-seconds>
    name=$1 url=$2 timeout=$3 waited=0
    printf '    waiting for %s at %s ' "$name" "$url"
    while ! http_ok "$url"; do
        if ! is_running "$name"; then
            echo
            warn "$name exited. Last lines of .logs/$name.log:"
            tail -n 30 "$LOG_DIR/$name.log" >&2
            exit 1
        fi
        if [ "$waited" -ge "$timeout" ]; then
            echo
            warn "$name did not become healthy within ${timeout}s. Last lines of .logs/$name.log:"
            tail -n 30 "$LOG_DIR/$name.log" >&2
            exit 1
        fi
        printf '.'
        sleep 2
        waited=$((waited + 2))
    done
    echo " up"
}

# ---------------------------------------------------------------- refuse double starts / port clashes
for name in ml-engine backend-gateway frontend demo-server-1 demo-server-2 demo-server-3 demo-server-4 demo-server-5; do
    if is_running "$name"; then
        die "$name is already running (pid $(head -n 1 "$PID_DIR/$name.pid")). Run scripts/stop-local.sh first."
    fi
    rm -f "$PID_DIR/$name.pid"
done
for port in 8000 8080 5173; do
    port_in_use "$port" && die "Port $port is already in use by another process. Free it and try again."
done
if [ "$WITH_DEMO" = 1 ]; then
    for port in 9001 9002 9003 9004 9005; do
        port_in_use "$port" && die "Port $port is already in use; drop --with-demo-backends to use the servers already there."
    done
fi

trap on_exit EXIT
trap 'exit 130' INT TERM

# ---------------------------------------------------------------- dependencies
VENV="$ROOT/ml-engine/.venv"
if [ ! -x "$VENV/bin/uvicorn" ]; then
    say "Creating ml-engine/.venv and installing requirements"
    [ -x "$VENV/bin/python" ] || python3 -m venv "$VENV"
    "$VENV/bin/python" -m pip install --quiet --upgrade pip >>"$LOG_DIR/setup.log" 2>&1 || true
    "$VENV/bin/python" -m pip install --quiet -r "$ROOT/ml-engine/requirements.txt" >>"$LOG_DIR/setup.log" 2>&1 \
        || { tail -n 20 "$LOG_DIR/setup.log" >&2; die "pip install failed (full log: .logs/setup.log)"; }
fi

if [ ! -d "$ROOT/frontend/node_modules" ]; then
    say "Installing frontend/node_modules (npm install)"
    (cd "$ROOT/frontend" && npm install --no-audit --no-fund >>"$LOG_DIR/setup.log" 2>&1) \
        || { tail -n 20 "$LOG_DIR/setup.log" >&2; die "npm install failed (full log: .logs/setup.log)"; }
fi

JAR=$(ls "$ROOT"/backend-gateway/target/backend-gateway-*.jar 2>/dev/null | grep -v '\.original$' | head -n 1 || true)
if [ "${SKIP_GATEWAY_BUILD:-0}" = 1 ] && [ -n "$JAR" ]; then
    ok "Reusing $(basename "$JAR") (SKIP_GATEWAY_BUILD=1)"
elif [ -z "$JAR" ] || [ -n "$(find "$ROOT/backend-gateway/src/main" "$ROOT/backend-gateway/pom.xml" -newer "$JAR" -type f 2>/dev/null | head -n 1)" ]; then
    say "Building backend-gateway (mvn package -DskipTests, first run downloads dependencies)"
    (cd "$ROOT/backend-gateway" && mvn -q -B -DskipTests package >"$LOG_DIR/gateway-build.log" 2>&1) \
        || { tail -n 30 "$LOG_DIR/gateway-build.log" >&2; die "Gateway build failed (full log: .logs/gateway-build.log)"; }
    JAR=$(ls "$ROOT"/backend-gateway/target/backend-gateway-*.jar | grep -v '\.original$' | head -n 1)
else
    ok "backend-gateway jar is up to date"
fi

# ---------------------------------------------------------------- start
if [ "$WITH_DEMO" = 1 ]; then
    say "Starting demo backends on 9001-9005"
    for i in 1 2 3 4 5; do
        start "demo-server-$i" "$ROOT/demo-backend" "server.py" python3 server.py --port "900$i" --name "Server-$i"
    done
fi

say "Starting ml-engine on :8000"
start ml-engine "$ROOT/ml-engine" "uvicorn" "$VENV/bin/uvicorn" app.main:app --host 127.0.0.1 --port 8000
wait_for ml-engine http://127.0.0.1:8000/health 60

say "Starting backend-gateway on :8080"
start backend-gateway "$ROOT/backend-gateway" "java" java -jar "$JAR"
wait_for backend-gateway http://127.0.0.1:8080/actuator/health "${GATEWAY_STARTUP_TIMEOUT:-240}"

say "Starting dashboard on :5173"
start frontend "$ROOT/frontend" "vite" node node_modules/vite/bin/vite.js --port 5173 --strictPort
wait_for frontend http://localhost:5173/ 60

if [ "$WITH_DEMO" = 1 ]; then
    for i in 1 2 3 4 5; do wait_for "demo-server-$i" "http://127.0.0.1:900$i/health" 15; done
else
    for i in 1 2 3; do
        http_ok "http://127.0.0.1:900$i/health" \
            || warn "Nothing healthy on :900$i. Start your servers or rerun with --with-demo-backends."
    done
fi

FAILED=0
cat <<EOF

SmartLB-AI is running.

  Dashboard      http://localhost:5173
  Proxied site   http://sample-clg.local:8080   (needs '127.0.0.1 sample-clg.local' in /etc/hosts)
  Gateway API    http://localhost:8080/actuator/health
  ML engine      http://localhost:8000/docs

  Drive a demo:  python3 scripts/demo_traffic.py --chaos
  Autoscaling:   python3 scripts/demo_autoscale.py        (needs --with-demo-backends: Server-1..5)
  Logs:          .logs/      Stop: scripts/stop-local.sh

EOF
