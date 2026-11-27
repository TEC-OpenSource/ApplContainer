#!/bin/sh
set -eu
umask 077
dir=${BACKUP_DIR:-/backup}
export TZ=${TZ:-Asia/Seoul}
time=${BACKUP_TIME:-02:00}
days=${BACKUP_RETENTION_DAYS:-30}
case "$days" in ''|*[!0-9]*|0) exit 2;; esac
case "$time" in [01][0-9]:[0-5][0-9]|2[0-3]:[0-5][0-9]) ;; *) exit 2;; esac
test -f "/usr/share/zoneinfo/$TZ"
if [ "$(id -u)" = 0 ]; then
    install -d -m 700 -o postgres -g postgres "$dir"
    exec gosu postgres sh "$0" "$@"
fi
script=$(realpath "$0")
cd "$dir"
run() (
    exec 9>.backup.lock
    flock -n 9 || exit 1
    stamp=$(date +%Y%m%d_%H%M%S)
    day=${stamp%_*}
    if [ "$1" = scheduled ] && [ "$(cat .last-scheduled 2>/dev/null || true)" = "$day" ]; then exit 0; fi
    name="applcontainer_$stamp.dump"
    test ! -e "$name"
    start=$(date +%s)
    tmp=$(mktemp .dump.XXXXXXXX)
    trap 'rc=$?; rm -f "$tmp" "$tmp.sha256"; if [ "$rc" != 0 ]; then echo "backup FAILURE $stamp elapsed=$(( $(date +%s) - start ))s" >&2; fi' EXIT
    pg_dump --no-password --format=custom --compress=gzip:6 --file="$tmp"
    pg_restore --list "$tmp" >/dev/null
    pg_restore --exit-on-error --file=/dev/null "$tmp"
    digest=$(sha256sum "$tmp" | cut -d' ' -f1)
    printf '%s  %s\n' "$digest" "$name" > "$tmp.sha256"
    printf '%s  %s\n' "$digest" "$tmp" | sha256sum -c - >/dev/null
    mv "$tmp.sha256" "$name.sha256"
    mv "$tmp" "$name"
    sha256sum -c "$name.sha256" >/dev/null
    echo "backup SUCCESS $name bytes=$(stat -c%s "$name") elapsed=$(( $(date +%s) - start ))s"
    if [ "$1" = scheduled ]; then printf '%s\n' "$day" > .last-scheduled; fi
    find . -maxdepth 1 -type f -name 'applcontainer_????????_??????.dump' -mmin "+$((days * 1440))" -exec sh -c 'for f do rm -f -- "$f" "$f.sha256"; done' sh {} +
)
case "${1:-schedule}" in
    manual|scheduled) run "$1";;
    schedule)
        while :; do
            now=$(date +%H:%M)
            if [ "$now" = "$time" ] || [ "$now" \> "$time" ]; then sh "$script" scheduled || echo "backup scheduled attempt failed" >&2; fi
            sleep 30 &
            wait "$!"
        done;;
    *) exit 2;;
esac
