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
            META_ROLE|CRUD_ROLE|QUERY_ROLE|DDL_ROLE|MIGRATION_ROLE|META_USER|CRUD_USER|QUERY_USER|DDL_USER|MIGRATION_USER|META_PASSWORD|CRUD_PASSWORD|QUERY_PASSWORD|DDL_PASSWORD|MIGRATION_PASSWORD|native.properties|spring.flyway.url|POSTGRES_PASSWORD|MYSQL_ROOT_PASSWORD|ADMIN_PASSWORD) ;;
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
        if [ ! -s "$dir/spring.flyway.url" ] && [ -f /run/appl-vault/connection.cms ]; then
            decrypt /run/appl-vault/connection.cms
        fi
        unset META_USER CRUD_USER QUERY_USER DDL_USER MIGRATION_USER SPRING_FLYWAY_USER
        unset META_PASSWORD CRUD_PASSWORD QUERY_PASSWORD DDL_PASSWORD MIGRATION_PASSWORD
        export APPL_ENCRYPTED=true
        if [ -s "$dir/native.properties" ]; then
            for role in META CRUD QUERY DDL; do
                test -s "$dir/${role}_USER" && test -s "$dir/${role}_PASSWORD" || exit 1
            done
            if [ -f /run/appl-vault/native-admin.cms ]; then
                decrypt /run/appl-vault/native-admin.cms
                export APPL_INITIAL_ADMIN=true
            fi
            mv "$dir/native.properties" /run/appl-private/native.properties
            export APPL_SITE_CONFIG=file:/run/appl-private/native.properties
            export SPRING_CONFIG_IMPORT=file:/run/appl-private/native.properties,configtree:/run/appl-private/config/
            export SPRING_FLYWAY_ENABLED=false
            exec java -jar /opt/application/app.jar
        fi
        if [ -f /run/appl-vault/bootstrap.cms ]; then decrypt /run/appl-vault/bootstrap.cms; fi
        for field in META_USER CRUD_USER QUERY_USER DDL_USER MIGRATION_USER; do
            test -s "$dir/$field" || { echo 'Missing encrypted DB account. Run credentials.py was-accounts.' >&2; exit 1; }
        done
        if [ -f /etc/appl-db/application.properties ]; then
            test -d /etc/appl-db/templates || { echo 'Install the WAS-only db-site configuration.' >&2; exit 1; }
            # Only installations using SQL templates require SQL identifier validation.
            rules=/run/appl-private/accounts.sed
            : > "$rules"
            for field in META_USER CRUD_USER QUERY_USER DDL_USER MIGRATION_USER; do
                role_file="$dir/${field%_USER}_ROLE"
                if [ ! -f "$role_file" ]; then cp "$dir/$field" "$role_file"; fi
                role=$(cat "$role_file")
                case "$role" in ''|[!a-z]*|*[!a-z0-9_]*) exit 1;; esac
                printf 's/@%s@/%s/g\n' "$field" "$role" >> "$rules"
            done
            mkdir -p /run/appl-private/migration
            for template in /etc/appl-db/templates/V*__*.sql; do
                sed -f "$rules" "$template" > "/run/appl-private/migration/${template##*/}"
            done
            rm -f "$rules"
        fi
        cp "$dir/MIGRATION_USER" "$dir/spring.flyway.user"
        unset role
        export SPRING_CONFIG_IMPORT=optional:file:/etc/appl-db/application.properties,configtree:/run/appl-private/config/
        exec java -jar /opt/application/app.jar;;
    postgres)
        chown -R postgres:postgres "$dir"
        export POSTGRES_PASSWORD_FILE="$dir/POSTGRES_PASSWORD"
        # PostgreSQL creates a version directory as root before switching to its service UID.
        umask 022
        exec docker-entrypoint.sh "$@";;
    mysql)
        chown -R mysql:mysql "$dir"
        export MYSQL_ROOT_PASSWORD_FILE="$dir/MYSQL_ROOT_PASSWORD"
        umask 022
        exec docker-entrypoint.sh "$@";;
    *) exit 2;;
esac
