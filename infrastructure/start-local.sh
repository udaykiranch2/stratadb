#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

if [[ $# -eq 0 ]]; then
  build_strata
elif [[ $# -ne 1 || "$1" != --skip-build ]]; then
  echo 'Usage: start-local.sh [--skip-build]' >&2
  exit 2
fi
[[ -f "$strata_server" ]] || { echo 'Server JAR missing. Run without --skip-build.' >&2; exit 1; }
cd -- "$strata_root"
exec "$strata_java" -jar "$strata_server"
