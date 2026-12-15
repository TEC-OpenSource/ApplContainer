#!/bin/sh
# Source checkout only. Pass local DB passwords to Compose without evaluating shell input.
set -eu
cd "$(dirname "$0")/.."
test -f pom.xml || exit 1
if [ ! -f db.properties ]; then
    echo 'Copy db.local.properties.example to db.properties and set local passwords.' >&2
    exit 1
fi
while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in
        ''|'#'*) ;;
        POSTGRES_PASSWORD=*|MYSQL_ROOT_PASSWORD=*|META_PASSWORD=*|CRUD_PASSWORD=*|QUERY_PASSWORD=*|DDL_PASSWORD=*|MIGRATION_PASSWORD=*)
            export "$line" ;;
        *) echo 'Use db.local.properties.example for local Compose.' >&2; exit 1 ;;
    esac
done < db.properties
if command -v podman-compose >/dev/null 2>&1; then
    exec podman-compose "$@"
fi
exec podman compose "$@"
