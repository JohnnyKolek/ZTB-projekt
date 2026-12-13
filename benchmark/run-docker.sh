#!/usr/bin/env bash
# Uruchamia runner w kontenerze (Docker Desktop na Windows, Git Bash).
# Użycie: bash benchmark/run-docker.sh [request.json]
#
# Jar buduje Maven na hoście. Runner działa w kontenerze z --network host,
# więc łączy się z bazami przez 127.0.0.1 jak dotąd, ale bez przekierowania
# portów Windows -> Docker Desktop, które dodawało ok. 40 ms do większych zapytań.
# Repo jest montowane pod ścieżką, którą Docker Desktop nadaje katalogom hosta
# (/run/desktop/mnt/host/c/...). Dzięki temu docker compose wołany przez
# scripts/*.sh tworzy te same bind mounty (infra/, data/) co przy starcie z Windows.
set -euo pipefail

if (( $# > 1 )); then
    echo "Usage: bash benchmark/run-docker.sh [request.json]" >&2
    exit 2
fi

benchmark_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(cd "$benchmark_dir/.." && pwd)"
request="${1:-$benchmark_dir/example-run.json}"
request="$(cd "$(dirname "$request")" && pwd)/$(basename "$request")"
[[ -f "$request" ]] || { echo "Benchmark request not found: $request" >&2; exit 2; }
case "$request" in
    "$root"/*) ;;
    *) echo "Request must be inside the repository: $request" >&2; exit 2 ;;
esac

if command -v cygpath >/dev/null 2>&1; then
    host_root="$(cygpath -w "$root")"
    mount_root="/run/desktop/mnt/host$(cygpath -u "$root")"
else
    host_root="$root"
    mount_root="$root"
fi
container_request="$mount_root/${request#"$root"/}"

(cd "$benchmark_dir" && mvn -q package)
MSYS_NO_PATHCONV=1 docker build -q -t ztbd-runner - < "$benchmark_dir/Dockerfile.runner" >/dev/null

MSYS_NO_PATHCONV=1 exec docker run --rm --network host \
    -v /var/run/docker.sock:/var/run/docker.sock \
    -v "$host_root:$mount_root" \
    -w "$mount_root/benchmark" \
    -e BENCHMARK_BASH=bash \
    ztbd-runner java -jar target/benchmark-0.1.0.jar \
    --spring.main.web-application-type=none --benchmark.request="$container_request"
