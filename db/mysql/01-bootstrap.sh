# Sourced by the official MySQL entrypoint. Values are never written to the SQL log.
(
set -e
for name in policy_data table_data hr_data log_data; do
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
account migration_user MIGRATION_PASSWORD
account ddl_user DDL_PASSWORD
account app_user APP_PASSWORD
account query_user QUERY_PASSWORD
account crud_user CRUD_PASSWORD
docker_process_sql <<'SQL'
GRANT ALL ON policy_data.* TO migration_user WITH GRANT OPTION;
GRANT ALL ON hr_data.* TO migration_user WITH GRANT OPTION;
GRANT ALL ON log_data.* TO migration_user WITH GRANT OPTION;
GRANT SELECT,INSERT,UPDATE,DELETE ON table_data.* TO crud_user;
GRANT SELECT ON table_data.* TO query_user;
-- DDL grants for an external database are supplied by configure-db.py.
CREATE FUNCTION policy_data.physical_id(t varchar(64)) RETURNS bigint
 READS SQL DATA SQL SECURITY DEFINER
 RETURN (SELECT TABLE_ID FROM information_schema.innodb_tables WHERE BINARY NAME=BINARY CONCAT('table_data/',t));
CREATE FUNCTION policy_data.has_foreign_keys(t varchar(64)) RETURNS boolean
 READS SQL DATA SQL SECURITY DEFINER
 RETURN EXISTS(SELECT 1 FROM information_schema.key_column_usage WHERE
   (table_schema='table_data' AND table_name=t AND referenced_table_name IS NOT NULL) OR
   (referenced_table_schema='table_data' AND referenced_table_name=t));
GRANT EXECUTE ON FUNCTION policy_data.has_foreign_keys TO ddl_user;
GRANT EXECUTE ON FUNCTION policy_data.physical_id TO ddl_user,query_user,crud_user;
SQL
# FULL only. Keep all DDL privileges on one exact database pattern.
if [ "$(docker_process_sql --batch --skip-column-names --execute='SELECT @@GLOBAL.partial_revokes')" = 1 ]; then
    docker_process_sql --execute='GRANT CREATE,ALTER,DROP,TRIGGER,SELECT,INSERT ON `table_data`.* TO ddl_user;'
else
    docker_process_sql --execute='GRANT CREATE,ALTER,DROP,TRIGGER,SELECT,INSERT ON `table\_data`.* TO ddl_user;'
fi
)
