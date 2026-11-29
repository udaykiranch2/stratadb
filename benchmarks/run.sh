#!/usr/bin/env bash
set -euo pipefail
source "$(dirname -- "${BASH_SOURCE[0]}")/../infrastructure/common.sh"

engine=${1:-SYNC}
operations=${2:-10000}
core="$strata_root/storage-core/target/classes"
classes="$strata_root/benchmarks/target/native"
sources="$strata_root/benchmarks/src/main/java/dev/stratadb/benchmarks"
javac=${strata_java_home:+$strata_java_home/bin/}javac
[[ -d "$core" ]] || build_strata >&2
mkdir -p -- "$classes" "$strata_root/.local/benchmarks"
results=$(mktemp -d "$strata_root/.local/benchmarks/run.XXXXXXXX")
"$javac" --release 21 -encoding UTF-8 -cp "$core" -d "$classes" \
  "$sources/BenchmarkData.java" "$sources/BenchmarkMain.java"
jvm_options=(-Xmx512m)
profile_args=()
if [[ $# -ge 3 ]]; then
  jvm_options+=("-Djava.io.tmpdir=$results")
  profile_args+=("$3")
fi
exec "$strata_java" "${jvm_options[@]}" -cp "$classes:$core" dev.stratadb.benchmarks.BenchmarkMain \
  "$engine" "$operations" "$results" "${profile_args[@]}"
