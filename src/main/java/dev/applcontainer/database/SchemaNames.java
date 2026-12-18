package dev.applcontainer.database;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Physical database names selected at startup. Only expand application-owned SQL templates. */
public record SchemaNames(String tables, String users, String logs, boolean mysql, Map<String, String> names) {
    private static final Pattern MARKER = Pattern.compile("\\{(policies|users|logs)\\}(?:\\.([a-z_]+))?");
    private static final Set<String> REGISTRY = Set.of(
            "table_registry", "table_permissions", "row_permissions", "row_edit_grants",
            "attribute_mappings", "import_requests");
    private static final Set<String> SYSTEM = Set.of(
            "users", "user_attributes", "user_attribute_columns", "eai_settings", "im_settings",
            "policy_lock", "table_registry", "table_permissions", "row_permissions", "row_edit_grants",
            "attribute_mappings", "import_requests", "audit_log", "update_undo", "bulk_update_previews",
            "flyway_schema_history");

    public SchemaNames(String tables, String users, String logs) {
        this(tables, users, logs, false, Map.of());
    }

    public SchemaNames {
        names = Map.copyOf(names);
        for (var entry : names.entrySet()) {
            // Legacy login names are not SQL identifiers.
            if (!Set.of("crud_user", "query_user").contains(entry.getKey())) validate(entry.getValue());
        }
        var schemas = List.of(tables, users, logs, names.getOrDefault("policy_data", "policy_data"));
        if (schemas.stream().distinct().count() != 1
                && schemas.stream().map(n -> n.toLowerCase(Locale.ROOT)).distinct().count() != schemas.size())
            throw new IllegalArgumentException("Use one shared schema or distinct schema names");
        var relations = new HashSet<String>();
        for (var key : SYSTEM) {
            if (!relations.add(names.getOrDefault(key, key).toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("Duplicate system table");
        }
        for (String schema : schemas) {
            validate(schema);
            if (Set.of("init_system_data", "init_table_data", "information_schema",
                    "public", "mysql", "performance_schema", "sys").contains(schema.toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("DB schema name");
        }
    }

    private static void validate(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (!name.matches("[a-zA-Z][a-zA-Z0-9_]{0,62}") || lower.startsWith("pg_")
                || lower.startsWith("appl_work_") || lower.startsWith("appl_saved_"))
            throw new IllegalArgumentException("Invalid database identifier");
    }

    public String policies() {
        return physical("policy_data");
    }

    public boolean single() {
        return tables.equals(users) && tables.equals(logs) && tables.equals(policies());
    }

    public boolean systemTable(String name) {
        return (single() ? SYSTEM : REGISTRY).stream().anyMatch(key -> physical(key).equalsIgnoreCase(name));
    }

    // Registry entries are not a substitute for checking the physical name.
    public boolean businessTable(String name) {
        if (name == null || systemTable(name)) return false;
        if (!mysql) return true;
        String lower = name.toLowerCase(Locale.ROOT);
        return name.matches("[A-Za-z_][A-Za-z_0-9]{0,63}")
                && !lower.startsWith("appl_work_")
                && !lower.startsWith("appl_saved_");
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
        // Preserve existing trigger bodies when both names use the built-in spelling.
        if (mysql && catalog.equals(schema) && physical(relation).equals(relation))
            return catalog + "." + relation;
        return quote(catalog) + "." + quote(physical(relation));
    }

    public Object uuid(java.util.UUID id) {
        return mysql && id != null ? id.toString() : id;
    }

    public Map<String, String> placeholders() {
        return Map.of("tables", tables, "users", users, "logs", logs, "policies", policies());
    }

    private String quote(String identifier) {
        String quote = mysql ? "`" : "\"";
        return quote + identifier + quote;
    }

    public String sql(String template) {
        return MARKER.matcher(template).replaceAll(match -> {
            String schema = switch (match.group(1)) {
                case "policies" -> policies();
                case "users" -> users;
                default -> logs;
            };
            String relation = match.group(2);
            return quote(schema) + (relation == null ? "" : "." + quote(physical(relation)));
        });
    }
}
