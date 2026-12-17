#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
project=${COMPOSE_PROJECT_NAME:-applcontainer}
compose=compose.yaml
if [ -f deployment-target ]; then
    case "$(cat deployment-target)" in
        full|application) ;;
        *) echo 'Check deployment-target.' >&2; exit 2 ;;
    esac
    if [ "$#" -ne 0 ]; then echo 'Usage: sh scripts/stop.sh' >&2; exit 2; fi
    if [ "$(cat deployment-target)" = full ]; then
        exec python3 scripts/full-service.py stop "$project"
    fi
elif [ -f pom.xml ]; then
    case "${1:-local}/${2:-postgres}" in
        external/postgres) compose=compose.external.yaml ;;
        external/mysql) compose=compose.mysql.external.yaml ;;
        local/postgres) exec sh scripts/local-compose.sh -p "$project" stop ;;
        *) echo 'Check the database and installation mode.' >&2; exit 2 ;;
    esac
else
    echo 'Run scripts/select-install.py first.' >&2
    exit 2
fi
exec sh scripts/compose.sh -p "$project" -f "$compose" stop
