#!/bin/sh
set -eu
scripts=$(CDPATH= cd "$(dirname "$0")" && pwd -P)
exec python3 -B "$scripts/relocate.py" "$@"
