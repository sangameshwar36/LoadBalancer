#!/bin/sh
# SmartLB-AI: stop every process that scripts/start-local.sh started (tracked in .pids/).
# Sends SIGTERM (children too), waits up to 15 s per process, then SIGKILL. Safe to run twice.
set -u

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
PID_DIR="$ROOT/.pids"

if [ ! -d "$PID_DIR" ] || [ -z "$(ls "$PID_DIR"/*.pid 2>/dev/null)" ]; then
    echo "Nothing to stop (no .pids/*.pid)."
    exit 0
fi

stop_one() {  # stop_one <name>
    name=$1
    file="$PID_DIR/$name.pid"
    [ -f "$file" ] || return 0
    pid=$(sed -n 1p "$file")
    marker=$(sed -n 2p "$file")
    if [ -z "$pid" ] || ! kill -0 "$pid" 2>/dev/null; then
        echo "  $name: not running"
        rm -f "$file"
        return 0
    fi
    # PID reuse guard: only kill it if it still looks like what we started.
    cmdline=$(ps -p "$pid" -o command= 2>/dev/null || true)
    case "$cmdline" in
        *"$marker"*) ;;
        *) echo "  $name: pid $pid is now '$cmdline', not ours; leaving it alone"; rm -f "$file"; return 0 ;;
    esac
    printf '  %s: stopping pid %s ' "$name" "$pid"
    pkill -TERM -P "$pid" 2>/dev/null || true
    kill -TERM "$pid" 2>/dev/null || true
    waited=0
    while kill -0 "$pid" 2>/dev/null && [ "$waited" -lt 15 ]; do
        printf '.'
        sleep 1
        waited=$((waited + 1))
    done
    if kill -0 "$pid" 2>/dev/null; then
        pkill -KILL -P "$pid" 2>/dev/null || true
        kill -KILL "$pid" 2>/dev/null || true
        echo " killed"
    else
        echo " stopped"
    fi
    rm -f "$file"
}

echo "Stopping SmartLB-AI"
# Reverse start order: dashboard, gateway, ml-engine, then the demo servers.
for name in frontend backend-gateway ml-engine demo-server-1 demo-server-2 demo-server-3 demo-server-4 demo-server-5; do
    stop_one "$name"
done
# Anything else someone dropped in .pids/
for file in "$PID_DIR"/*.pid; do
    [ -f "$file" ] && stop_one "$(basename "$file" .pid)"
done
echo "Done."
