#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
project=${COMPOSE_PROJECT_NAME:-applcontainer}
if [ ! -f deployment-target ] && [ ! -f pom.xml ]; then
    echo 'Run scripts/select-install.py first.' >&2
    exit 2
fi
target=full
if [ -f deployment-target ]; then target=$(cat deployment-target); fi
mode=
initial=
compose=compose.yaml
case "$target/${1:-local}" in
    full/local|application/local) ;;
    application/--initial-admin) initial=--initial-admin;;
    full/external)
        if [ -f deployment-target ] || [ ! -f pom.xml ]; then exit 2; fi
        engine=${2:-postgres}
        case "$engine" in postgres|mysql) mode="--external --engine $engine";; *) exit 2;; esac
        compose=compose.external.yaml
        if [ "$engine" = mysql ]; then compose=compose.mysql.external.yaml; fi;;
    *) echo 'Check installation directory and start mode.' >&2; exit 2;;
esac
if [ "$target" = full ] && [ -f deployment-target ] && [ ! -f .vault/ready ]; then
    python3 scripts/credentials.py init --project "$project"
fi
if [ "$target" = application ] && [ ! -f db.properties ]; then
    echo 'Check db.properties in the installation directory.' >&2
    exit 1
fi
if [ -f db.properties ] && { [ "$target" = application ] || [ -n "$mode" ]; }; then
    python3 scripts/credentials.py apply-file --project "$project" $mode $initial
fi
python3 scripts/credentials.py check --project "$project" $mode
if [ "$target" = full ] && [ -f deployment-target ]; then
    # Pass only the validated pool settings. Never source DB credentials as shell code.
    while IFS='=' read -r key value || [ -n "$key" ]; do
        case "$key" in
            DB_POOL_SIZE|DB_CONNECTION_TIMEOUT_MS) export "$key=$value";;
        esac
    done < db.properties
fi
if command -v podman-compose >/dev/null 2>&1; then
    podman-compose -p "$project" -f "$compose" up --no-build -d
else
    podman compose -p "$project" -f "$compose" up --no-build -d
fi
service=application
id=$(podman ps -aq --filter "label=io.podman.compose.project=$project" --filter "label=com.docker.compose.service=$service")
if [ -z "$id" ]; then
    id=$(podman ps -aq --filter "label=com.docker.compose.project=$project" --filter "label=com.docker.compose.service=$service")
fi
test -n "$id"
i=0
while [ "$i" -lt 90 ]; do
    if podman exec "$id" curl -fsS http://127.0.0.1:8080/actuator/health/readiness >/dev/null 2>&1; then
        python3 scripts/credentials.py finish --project "$project" $mode
        exit 0
    fi
    sleep 2
    i=$((i+1))
done
echo "$service health check failed. Check the container logs." >&2
exit 1
