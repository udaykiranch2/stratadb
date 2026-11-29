#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

if [[ $# -eq 0 ]]; then
  build_strata
elif [[ $# -ne 1 || "$1" != --skip-build ]]; then
  echo 'Usage: demo.sh [--skip-build]' >&2
  exit 2
fi
[[ -f "$strata_server" && -f "$strata_client" ]] || {
  echo 'Server or client JAR missing. Run without --skip-build.' >&2
  exit 1
}

mkdir -p -- "$strata_root/.local/demo"
demo_dir=$(mktemp -d "$strata_root/.local/demo/run.XXXXXXXX")
export STRATADB_HOST=127.0.0.1 STRATADB_PORT=0 STRATADB_DATA_DIR="$demo_dir/data"
export STRATADB_DURABILITY=SYNC STRATADB_MEMTABLE_BYTES=4194304
server_pid=
port=

stop_server() {
  if [[ -n "$server_pid" ]]; then
    kill -KILL "$server_pid" 2>/dev/null || true
    wait "$server_pid" 2>/dev/null || true
    server_pid=
  fi
}
trap stop_server EXIT
trap 'exit 1' INT TERM

start_server() {
  local log="$demo_dir/$1.log"
  "$strata_java" -jar "$strata_server" >"$log" 2>&1 &
  server_pid=$!
  for ((attempt = 0; attempt < 200; attempt++)); do
    port=$(sed -n 's/.*event=server_ready host=[^ ]* port=\([0-9][0-9]*\).*/\1/p' "$log")
    [[ -z "$port" ]] || return 0
    kill -0 "$server_pid" 2>/dev/null || break
    sleep 0.10
  done
  echo "Demo server failed to start. See $log." >&2
  return 1
}

start_server before
echo "Writing two keys and deleting one on port $port"
before=$(printf '%s\n' 'PUT retained acknowledged value' 'PUT removed old value' 'DELETE removed' 'EXIT' |
  "$strata_java" -jar "$strata_client" --host 127.0.0.1 --port "$port" | tr -d '\r')
printf '%s\n' "$before"
[[ "$before" == $'OK\nOK\nOK' ]] || { echo 'Initial writes failed.' >&2; exit 1; }
stop_server
echo 'Terminated the server without a graceful shutdown. Restarting with the same data.'
start_server after
after=$(printf '%s\n' 'GET retained' 'GET removed' 'STATS' 'EXIT' |
  "$strata_java" -jar "$strata_client" --host 127.0.0.1 --port "$port" | tr -d '\r')
printf '%s\n' "$after"
[[ "$after" == $'VALUE acknowledged value\nNOT_FOUND\n'*'replayedRecords=3'* ]] || {
  echo 'Recovery did not match the acknowledged operations.' >&2
  exit 1
}
echo "Recovery verified. Data and logs in $demo_dir"
