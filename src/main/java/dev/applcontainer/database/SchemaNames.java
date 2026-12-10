package dev.applcontainer.database;

import java.util.Map;
import java.util.Set;

public record SchemaNames(String tables, String users, String logs, boolean mysql) {
    public SchemaNames(String tables, String users, String logs) {
        this(tables, users, logs, false);
    }

    public Object uuid(java.util.UUID id) {
        return mysql && id != null ? id.toString() : id;
    }

    public SchemaNames {
        if (mysql
                && !(tables.equals("table_data")
                        && users.equals("hr_data")
                        && logs.equals("log_data")))
            throw new IllegalArgumentException(
                    "MySQL bootstrap catalog names must match the installation");

        for (String name : Set.of(tables, users, logs)) {
            if (!name.matches("[a-z][a-z0-9_]{0,62}")
                    || name.startsWith("pg_")
                    || Set.of("app_meta", "managed_data", "information_schema", "public")
                            .contains(name)) throw new IllegalArgumentException("DB schema name");
        }
    }

    public Map<String, String> placeholders() {
        return Map.of("tables", tables, "users", users, "logs", logs);
    }

    /** Expand schema markers in application-owned SQL before binding any user values. */
    public String sql(String template) {
        if (mysql)
            return template.replace("{tables}", "`app_policy`")
                    .replace("{users}", "`" + users + "`")
                    .replace("{logs}", "`" + logs + "`");
        return template.replace("{tables}", "\"" + tables + "\"")
                .replace("{users}", "\"" + users + "\"")
                .replace("{logs}", "\"" + logs + "\"");
    }
}
