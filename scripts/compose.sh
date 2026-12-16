#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

# Compose only discovers .env automatically. Keep explicit local overrides.
use_default=true
for arg do
    case "$arg" in
        --env-file|--env-file=*) use_default=false; break ;;
        --) break ;;
    esac
done
if [ "$use_default" = true ]; then
    settings=env.properties
    if [ ! -e "$settings" ] && [ -f .env ]; then settings=.env; fi
    if [ ! -f "$settings" ]; then
        echo 'Check env.properties in the installation directory.' >&2
        exit 1
    fi
    set -- --env-file "$settings" "$@"
fi

if command -v podman-compose >/dev/null 2>&1; then
    exec podman-compose "$@"
fi
exec podman compose "$@"
