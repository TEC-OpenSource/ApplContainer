package dev.applcontainer.database;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Physical database names selected at startup. Only expand application-owned SQL templates. */
public record SchemaNames(String tables, String users, String logs, boolean mysql, Map<String, String> names) {
    private static final Pattern MARKER = Pattern.compile("\\{(tables|users|logs)\\}(?:\\.([a-z_]+))?");
    public SchemaNames(String tables, String users, String logs) {
        this(tables, users, logs, false, Map.of());
    }

    public SchemaNames {
        names = Map.copyOf(names);
        for (var entry : names.entrySet()) {
            // These grant targets go through the dialect's identifier quoting, never the SQL template.
            if (!Set.of("app_crud", "app_query").contains(entry.getKey())) validate(entry.getValue());
        }
        var schemas = mysql ? Set.of(tables, users, logs, names.getOrDefault("app_policy","app_policy"))
                : Set.of(tables, users, logs);
        for (String schema : schemas) {
            validate(schema);
            if (schema.startsWith("pg_") || Set.of("app_meta", "managed_data", "information_schema",
                    "public", "mysql", "performance_schema", "sys").contains(schema))
                throw new IllegalArgumentException("DB schema name");
        }
    }

    private static void validate(String name) {
        if (!name.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid database identifier");
    }

    public String physical(String logical) {
        return names.getOrDefault(logical, logical);
    }

    public String qualified(String schema, String relation) {
        String catalog = switch (schema) {
            case "hr_data" -> users;
            case "log_data" -> logs;
            case "table_data" -> tables;
            default -> physical(schema);
        };
        return catalog + "." + physical(relation);
    }

    public Object uuid(java.util.UUID id) {
        return mysql && id != null ? id.toString() : id;
    }

    public Map<String, String> placeholders() {
        return Map.of("tables", tables, "users", users, "logs", logs);
    }

    private String quote(String identifier) {
        String quote = mysql ? "`" : "\"";
        return quote + identifier + quote;
    }

    public String sql(String template) {
        return MARKER.matcher(template).replaceAll(match -> {
            String schema = switch (match.group(1)) {
                case "tables" -> mysql ? physical("app_policy") : tables;
                case "users" -> users;
                default -> logs;
            };
            String relation = match.group(2);
            return quote(schema) + (relation == null ? "" : "." + quote(physical(relation)));
        });
    }
}
