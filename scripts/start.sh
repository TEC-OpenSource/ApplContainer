#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
project=${COMPOSE_PROJECT_NAME:-applcontainer}
case "${1:-local}" in
    local) mode=; compose=compose.yaml;;
    external) mode=--external; compose=compose.external.yaml;;
    *) echo 'Usage: sh scripts/start.sh [external]' >&2; exit 2;;
esac
python3 scripts/credentials.py check --project "$project" $mode
podman-compose -p "$project" -f "$compose" up --no-build -d
id=$(podman ps -aq --filter "label=io.podman.compose.project=$project" --filter label=com.docker.compose.service=application)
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
echo 'Application health check failed. Check the application and PostgreSQL logs.' >&2
exit 1
