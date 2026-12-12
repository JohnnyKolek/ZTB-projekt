#!/usr/bin/env bash
set -euo pipefail

if (( $# > 1 )); then
    echo "Usage: bash benchmark/run.sh [request.json]" >&2
    exit 2
fi

benchmark_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
request="${1:-$benchmark_dir/example-run.json}"
request="$(cd "$(dirname "$request")" && pwd)/$(basename "$request")"
if [[ ! -f "$request" ]]; then
    echo "Benchmark request not found: $request" >&2
    exit 2
fi

cd "$benchmark_dir"
if command -v cygpath >/dev/null 2>&1; then
    request="$(cygpath -w "$request")"
    export BENCHMARK_BASH="${BENCHMARK_BASH:-$(cygpath -w "$(command -v bash)")}"
fi
mvn -q package
exec java -jar target/benchmark-0.1.0.jar \
    --spring.main.web-application-type=none --benchmark.request="$request"
