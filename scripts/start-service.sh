#!/bin/sh
# Encrypted deployment entry point. Plaintext exists only in this container's private tmpfs.
set -eu
umask 077
service=$1
shift
dir=/run/appl-private/config
mkdir -p "$dir"
chmod 700 "$dir"
decrypt() {
    openssl cms -decrypt -binary -inform DER -inkey /run/appl-key.pem -in "$1" -out "$dir/.verified"
    while IFS= read -r line; do
        name=${line%%=*}
        case "$name" in
            META_PASSWORD|CRUD_PASSWORD|QUERY_PASSWORD|DDL_PASSWORD|MIGRATION_PASSWORD|BACKUP_PASSWORD|POSTGRES_PASSWORD|ADMIN_PASSWORD) ;;
            *) exit 1;;
        esac
        printf '%s' "${line#*=}" | base64 -d > "$dir/$name"
        test -s "$dir/$name"
    done < "$dir/.verified"
    rm -f "$dir/.verified"
}
decrypt /run/appl-vault/secrets.cms
case "$service" in
    application)
        if [ -f /run/appl-vault/bootstrap.cms ]; then decrypt /run/appl-vault/bootstrap.cms; fi
        export SPRING_CONFIG_IMPORT=configtree:/run/appl-private/config/
        export APPL_ENCRYPTED=true
        exec java -jar /opt/application/app.jar;;
    postgres)
        chown -R postgres:postgres "$dir"
        export POSTGRES_PASSWORD_FILE="$dir/POSTGRES_PASSWORD"
        # PostgreSQL creates a version directory as root before switching to its service UID.
        umask 022
        exec docker-entrypoint.sh "$@";;
    backup)
        printf '*:*:*:*:' > "$dir/pgpass"
        sed -e 's/\\/\\\\/g' -e 's/:/\\:/g' "$dir/BACKUP_PASSWORD" >> "$dir/pgpass"
        printf '\n' >> "$dir/pgpass"
        rm -f "$dir/BACKUP_PASSWORD"
        chown -R postgres:postgres "$dir"
        exec sh /opt/appl-scripts/backup.sh;;
    *) exit 2;;
esac
