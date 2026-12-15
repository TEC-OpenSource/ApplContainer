#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
project=${COMPOSE_PROJECT_NAME:-applcontainer}
target=combined
if [ -f deployment-target ]; then target=$(cat deployment-target); fi
engine=postgres
if [ -f deployment-engine ]; then engine=$(cat deployment-engine); fi
mode=
compose=compose.yaml
case "$target/${1:-local}" in
    combined/local|application/local|database/local) ;;
    combined/external)
        mode=--external
        if [ ! -f deployment-engine ]; then
            engine=${2:-postgres}
            case "$engine" in postgres|mysql) mode="--external --engine $engine";; *) exit 2;; esac
        fi
        compose=compose.external.yaml
        if [ "$engine" = mysql ]; then compose=compose.mysql.external.yaml; fi;;
    *) echo 'Check installation directory and start mode.' >&2; exit 2;;
esac
# Old containers still carry their original restart policy until the old project is brought down.
if [ "$target" != application ] && [ -z "$mode" ]; then
    for label in io.podman.compose.project com.docker.compose.project; do
        previous=$(podman ps -aq --filter "label=$label=$project" --filter "label=com.docker.compose.service=backup")
        if [ -n "$previous" ]; then
            echo 'Stop the previous installation with its original Compose file. See docs/UPGRADE.txt.' >&2
            exit 1
        fi
    done
fi
if [ -f db.properties ] && { [ "$target" = application ] || [ -n "$mode" ]; }; then
    python3 scripts/credentials.py apply-file --project "$project" $mode
fi
python3 scripts/credentials.py check --project "$project" $mode
if command -v podman-compose >/dev/null 2>&1; then
    podman-compose -p "$project" -f "$compose" up --no-build -d
else
    podman compose -p "$project" -f "$compose" up --no-build -d
fi
service=application
if [ "$target" = database ]; then service=$engine; fi
id=$(podman ps -aq --filter "label=io.podman.compose.project=$project" --filter "label=com.docker.compose.service=$service")
if [ -z "$id" ]; then
    id=$(podman ps -aq --filter "label=com.docker.compose.project=$project" --filter "label=com.docker.compose.service=$service")
fi
test -n "$id"
i=0
while [ "$i" -lt 90 ]; do
    if [ "$service" = postgres ]; then
        set -- pg_isready -h 127.0.0.1 -U postgres
    elif [ "$service" = mysql ]; then
        set -- mysqladmin --protocol=tcp ping --silent
    else
        set -- curl -fsS http://127.0.0.1:8080/actuator/health/readiness
    fi
    if podman exec "$id" "$@" >/dev/null 2>&1; then
        python3 scripts/credentials.py finish --project "$project" $mode
        exit 0
    fi
    sleep 2
    i=$((i+1))
done
echo "$service health check failed. Check the container logs." >&2
exit 1
