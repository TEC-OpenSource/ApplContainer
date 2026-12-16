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
compose=compose.yaml
case "$target/${1:-local}" in
    full/local|application/local|application/--initial-admin) ;;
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
    python3 scripts/credentials.py apply-file --project "$project" $mode --auto-admin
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
application_container() {
    for label in io.podman.compose.project com.docker.compose.project; do
        ids=$(podman ps -aq --filter "label=$label=$project" --filter label=com.docker.compose.service=application)
        if [ -n "$ids" ]; then printf '%s\n' "$ids"; return; fi
    done
}
# podman-compose 1.0.6 cannot read the config hash of existing containers on newer Podman.
id=$(application_container)
if [ -n "$id" ]; then
    set -- start
else
    set -- up --no-build -d
fi
sh scripts/compose.sh -p "$project" -f "$compose" "$@"
id=$(application_container)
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
echo 'application health check failed. Check the container logs.' >&2
exit 1
