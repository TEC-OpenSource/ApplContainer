package dev.applcontainer.database;

import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.schema.TableDefinition;
import dev.applcontainer.web.Problem;

import java.sql.*;
import java.util.LinkedHashMap;
import java.util.Map;

public final class Mysql extends SqlDialect {
    public Mysql(SchemaNames names) {
        super(names);
    }

    public boolean mysql() {
        return true;
    }

    public String catalog(Connection c) {
        return schema();
    }

    public String rows(String name) {
        return table(name);
    }

    public String undoStamp(TableInfo.Column key) {
        return keyHash(quote(key.name()), key.nativeType());
    }

    private String keyHash(String column, String nativeType) {
        // A TIMESTAMP primary key represents the same instant in every writer's session time zone.
        String value = "timestamp".equalsIgnoreCase(nativeType) ? "UNIX_TIMESTAMP(" + column + ")" : column;
        return "SHA2(CAST(" + value + " AS BINARY),256)";
    }

    public String returning() {
        return "";
    }

    public String exact(String column) {
        return "BINARY " + column + " = BINARY ?";
    }

    String identity(boolean always) {
        return " AUTO_INCREMENT";
    }

    public String quote(String id) {
        if (id == null || id.isEmpty() || id.length() > 64 || id.indexOf(0) >= 0)
            throw Problem.invalid("식별자가 유효하지 않습니다.");
        return "`" + id.replace("`", "``") + "`";
    }

    // Application connections require NO_BACKSLASH_ESCAPES.
    public String literal(String value) {
        return value == null ? "NULL" : "'" + value.replace("'", "''") + "'";
    }

    public String defaultValue(TableDefinition.DataTypeDefinition type, String value) {
        return columnDefault(
                value,
                type.kind() == TableDefinition.Kind.BOOLEAN,
                type.kind() == TableDefinition.Kind.TEXT);
    }

    public String columnDefault(String value, boolean bool, boolean text) {
        if (bool && ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)))
            return value.equalsIgnoreCase("true") ? "1" : "0";
        return text && value != null ? "(" + literal(value) + ")" : literal(value);
    }

    public String type(TableDefinition.DataTypeDefinition type) {
        return switch (type.kind()) {
            case TIMESTAMP -> "DATETIME(6)";
            case BOOLEAN -> "BOOLEAN";
            default -> super.type(type);
        };
    }

    public void readOnly(Connection c, int seconds) throws SQLException {
        try (var s = c.createStatement()) {
            s.execute("SET SESSION max_execution_time=" + Math.multiplyExact(1000, seconds));
            s.execute("START TRANSACTION READ ONLY");
        }
    }

    public long relation(Connection c, String name) throws SQLException {
        try (var p = c.prepareStatement("SELECT COALESCE(" + names.qualified("policy_data","physical_id") + "(?),-1)")) {
            p.setString(1, name);
            try (var r = p.executeQuery()) {
                return r.next() ? r.getLong(1) : -1;
            }
        }
    }

    public Map<String, String> constraints(Connection c, String name) throws SQLException {
        var keys = new LinkedHashMap<String, String>();
        try (var p =
                c.prepareStatement(
                        """
                        SELECT constraint_name,constraint_type FROM information_schema.table_constraints
                        WHERE table_schema=? AND table_name=? AND constraint_type IN ('PRIMARY KEY','UNIQUE')
                        ORDER BY constraint_name
                        """)) {
            p.setString(1, schema());
            p.setString(2, name);
            try (var r = p.executeQuery()) {
                while (r.next()) keys.put(r.getString(1), r.getString(2));
            }
        }
        return keys;
    }

    public void lockRegistration(Connection c, String name) throws SQLException {
        try (var s = c.createStatement()) {
            s.executeQuery("SELECT * FROM " + table(name) + " LIMIT 0").close();
        }
    }

    // In a shared catalog the DDL login can manage only explicitly authorized business tables.
    public void tableAccess(Connection c, String name, boolean release) throws SQLException {
        if (!names.single()) return;
        if (names.systemTable(name)) throw Problem.denied();
        try (var p = c.prepareStatement("CALL " + table("appl_table_access") + "(?,?)")) {
            p.setString(1, name);
            p.setBoolean(2, release);
            p.execute();
        }
    }

    public void grant(Connection c, String name) throws SQLException {
        try (var s = c.createStatement()) {
            s.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON " + table(name) + " TO " + quote(names.physical("crud_user")));
            s.execute("GRANT SELECT ON " + table(name) + " TO " + quote(names.physical("query_user")));
        }
    }

    public void revoke(Connection c, String name) throws SQLException {
        try (var statement = c.createStatement()) {
            statement.execute(
                    "REVOKE IF EXISTS SELECT, INSERT, UPDATE, DELETE ON "
                            + table(name)
                            + " FROM " + quote(names.physical("crud_user")));
            statement.execute("REVOKE IF EXISTS SELECT ON " + table(name) + " FROM " + quote(names.physical("query_user")));
        }
    }

    public long register(Connection c, String name, long relation) throws SQLException {
        lockRegistration(c, name);
        if (relation(c, name) != relation) throw Problem.conflict();
        try (var del =
                        c.prepareStatement(
                                "DELETE FROM " + names.qualified("policy_data","table_registry") + " WHERE table_name=? AND"
                                        + " relation_id<>?");
                var insert =
                        c.prepareStatement(
                                "INSERT INTO " + names.qualified("policy_data","table_registry") + "(table_name,relation_id)"
                                        + " VALUES (?,?) ON DUPLICATE KEY UPDATE relation_id=?");
                var select =
                        c.prepareStatement(
                                "SELECT id FROM " + names.qualified("policy_data","table_registry") + " WHERE table_name=? AND"
                                        + " relation_id=?")) {
            del.setString(1, name);
            del.setLong(2, relation);
            del.executeUpdate();
            insert.setString(1, name);
            insert.setLong(2, relation);
            insert.setLong(3, relation);
            insert.executeUpdate();
            select.setString(1, name);
            select.setLong(2, relation);
            try (var r = select.executeQuery()) {
                if (!r.next()) throw Problem.conflict();
                return r.getLong(1);
            }
        }
    }

    public void checkRowReferences(Connection c, String name) throws SQLException {
        try (var p = c.prepareStatement("SELECT " + names.qualified("policy_data","has_foreign_keys") + "(?)")) {
            p.setString(1, name);
            try (var r = p.executeQuery()) {
                r.next();
                if (r.getBoolean(1))
                    throw Problem.invalid("외래 키가 있는 MySQL 테이블은 DBA가 별도로 관리해야 합니다.");
            }
        }
    }

    public void rowTriggers(Connection c, String physical, String registered, TableInfo.Column pk)
            throws SQLException {
        String key = quote(pk.name());
        String clear =
                "DELETE FROM " + names.qualified("policy_data","row_edit_grants") + " WHERE table_id IN (SELECT id FROM"
                        + " " + names.qualified("policy_data","table_registry") + " WHERE table_name="
                        + literal(registered)
                        + ") AND db_key=CAST(OLD."
                        + key
                        + " AS BINARY)";
        try (var s = c.createStatement()) {
            for (String event : new String[] {"DELETE", "UPDATE"}) {
                String prefix = "appl_" + event.toLowerCase(java.util.Locale.ROOT) + "_";
                String body =
                        event.equals("UPDATE")
                                ? "BEGIN IF NOT (BINARY OLD."
                                        + key
                                        + " <=> BINARY NEW."
                                        + key
                                        + ") THEN "
                                        + clear
                                        + "; END IF; END"
                                : clear;
                attachTrigger(c, s, physical, event, prefix, body);
                String invalidate = "DELETE FROM " + names.qualified("log_data","update_undo") + " WHERE table_id IN"
                        + " (SELECT id FROM " + names.qualified("policy_data","table_registry") + " WHERE table_name=" + literal(registered)
                        + ") AND row_stamp=" + keyHash("OLD." + key, pk.nativeType());
                attachTrigger(c, s, physical, event, prefix, invalidate);
            }
        }
    }

    private void attachTrigger(Connection c, Statement s, String physical, String event,
            String prefix, String body) throws SQLException {
        try (var check =
                c.prepareStatement(
                        "SELECT action_statement FROM information_schema.triggers WHERE"
                                + " trigger_schema=? AND event_object_table=? AND"
                                + " event_manipulation=? AND action_timing='AFTER' AND"
                                + " definer=CURRENT_USER()")) {
            check.setString(1, schema());
            check.setString(2, physical);
            check.setString(3, event);
            boolean exists = false;
            try (var found = check.executeQuery()) {
                while (found.next()) if (body.equals(found.getString(1))) exists = true;
            }
            if (exists) return;
        }
        s.execute(
                "CREATE TRIGGER "
                        + table(
                                prefix
                                        + java.util
                                                .UUID
                                                .randomUUID()
                                                .toString()
                                                .replace("-", ""))
                        + " AFTER "
                        + event
                        + " ON "
                        + table(physical)
                        + " FOR EACH ROW "
                        + body);
    }
}
