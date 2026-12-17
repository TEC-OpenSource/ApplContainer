#!/bin/sh
set -eu
scripts=$(CDPATH= cd "$(dirname "$0")" && pwd -P)
case "$#" in
    0) installation=$PWD; package=$scripts/.. ;;
    1) installation=$scripts/..; package=$1 ;;
    *) echo 'Usage: sh scripts/upgrade.sh [new-package-directory]' >&2; exit 2 ;;
esac
exec python3 -B "$scripts/upgrade.py" "$installation" "$package"
