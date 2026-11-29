#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

if [[ $# -gt 2 ]]; then
  echo 'Usage: cli.sh [host [port]]' >&2
  exit 2
fi
[[ -f "$strata_client" ]] || { echo 'Client JAR missing. Build StrataDB first.' >&2; exit 1; }
exec "$strata_java" -jar "$strata_client" --host "${1:-127.0.0.1}" --port "${2:-7075}"
