# Sourced by the official MySQL entrypoint. Values are never written to the SQL log.
(
set -e
for name in app_policy table_data hr_data log_data; do
    docker_process_sql --execute="CREATE DATABASE \`$name\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin"
done
account() {
    local password=${!2:-}
    if [ -z "$password" ]; then password=$(cat "/run/appl-private/config/$2"); fi
    test -n "$password"
    escaped=$(printf '%s' "$password" | sed "s/'/''/g")
    docker_process_sql <<SQL
SET SESSION sql_mode='NO_BACKSLASH_ESCAPES';
CREATE USER '$1'@'%' IDENTIFIED BY '$escaped';
SQL
}
account app_migration MIGRATION_PASSWORD
account app_ddl DDL_PASSWORD
account app_meta_user META_PASSWORD
account app_query QUERY_PASSWORD
account app_crud CRUD_PASSWORD
docker_process_sql <<'SQL'
GRANT ALL ON app_policy.* TO app_migration WITH GRANT OPTION;
GRANT ALL ON hr_data.* TO app_migration WITH GRANT OPTION;
GRANT ALL ON log_data.* TO app_migration WITH GRANT OPTION;
GRANT SELECT,INSERT,UPDATE,DELETE ON table_data.* TO app_ddl WITH GRANT OPTION;
GRANT LOCK TABLES,CREATE,ALTER,DROP,INDEX,TRIGGER ON table_data.* TO app_ddl;
CREATE FUNCTION app_policy.physical_id(t varchar(64)) RETURNS bigint
 READS SQL DATA SQL SECURITY DEFINER
 RETURN (SELECT TABLE_ID FROM information_schema.innodb_tables WHERE BINARY NAME=BINARY CONCAT('table_data/',t));
CREATE FUNCTION app_policy.has_foreign_keys(t varchar(64)) RETURNS boolean
 READS SQL DATA SQL SECURITY DEFINER
 RETURN EXISTS(SELECT 1 FROM information_schema.key_column_usage WHERE
   (table_schema='table_data' AND table_name=t AND referenced_table_name IS NOT NULL) OR
   (referenced_table_schema='table_data' AND referenced_table_name=t));
GRANT EXECUTE ON FUNCTION app_policy.has_foreign_keys TO app_ddl;
GRANT EXECUTE ON FUNCTION app_policy.physical_id TO app_ddl,app_query,app_crud;
SQL
)
