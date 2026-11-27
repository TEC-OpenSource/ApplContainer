package dev.applcontainer.database;

import java.util.Map;
import java.util.Set;

public record SchemaNames(String tables, String users, String logs) {
    public SchemaNames {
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
        return template.replace("{tables}", "\"" + tables + "\"")
                .replace("{users}", "\"" + users + "\"")
                .replace("{logs}", "\"" + logs + "\"");
    }
}
