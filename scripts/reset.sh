#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
if [ "$#" -ne 0 ]; then echo 'Usage: sh scripts/reset.sh' >&2; exit 2; fi
if [ ! -f deployment-target ] || [ "$(cat deployment-target)" != full ]; then
    echo 'reset.sh는 FULL 설치 디렉터리에서만 실행할 수 있습니다.' >&2
    exit 2
fi
exec python3 scripts/full-service.py reset "${COMPOSE_PROJECT_NAME:-applcontainer}"
