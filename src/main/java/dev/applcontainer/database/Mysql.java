package dev.applcontainer.database;

import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.schema.TableDefinition;
import dev.applcontainer.web.Problem;

import java.sql.*;
import java.util.LinkedHashMap;
import java.util.Map;

public final class Mysql extends SqlDialect {
    private final boolean objectsByDba;
    private final boolean managedIds;

    public Mysql(SchemaNames names) {
        this(names, false, false);
    }

    Mysql(SchemaNames names, boolean objectsByDba, boolean managedIds) {
        super(names);
        this.objectsByDba = objectsByDba;
        this.managedIds = managedIds;
    }

    // The installed identifier function determines how registry IDs are verified.
    // Never change an existing registry's ID scheme based on the selected logins.
    static boolean hasManagedIds(Stores.Store ddl) {
        var functions = ddl.sql().sql("""
                        SELECT LOWER(routine_name) FROM information_schema.routines
                        WHERE routine_schema=? AND routine_type='FUNCTION'
                          AND routine_name IN ('physical_id','appl_managed_id')
                        """).param(ddl.names().tables()).query(String.class).list();
        if (functions.size() != 1)
            throw new IllegalStateException("Check MySQL table identity function and DDL login EXECUTE privilege");
        return functions.getFirst().equals("appl_managed_id");
    }

    public boolean managedIds() {
        return managedIds;
    }

    public boolean objectsByDba() {
        return objectsByDba;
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
        String function = managedIds ? "appl_managed_id" : "physical_id";
        try (var p = c.prepareStatement("SELECT COALESCE(" + names.qualified("policy_data", function) + "(?),-1)")) {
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

    public void verifyAccess(Connection c, String name, Stores.Store crud, Stores.Store reader)
            throws SQLException {
        if (!names.businessTable(name)) throw Problem.denied();
        // Probe the effective privileges of each login, including its default roles.
        // Do not change active roles or evaluate grants using the DDL account.
        for (var store : java.util.List.of(crud, reader)) {
            Jdbc.connection(store.pool(), connection -> {
                try (var statement = connection.createStatement()) {
                    statement.executeQuery("SELECT * FROM " + table(name) + " LIMIT 0").close();
                }
                return null;
            });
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

    public void createBusinessTable(Connection c, TableDefinition definition) throws SQLException {
        if (objectsByDba) throw Problem.denied();
        try (var s = c.createStatement()) {
            if (!managedIds) {
                s.execute(create(definition));
                return;
            }
            // Publish the table only after its identity and cleanup hooks are complete.
            String work = "appl_work_" + java.util.UUID.randomUUID().toString().replace("-", "");
            s.execute(create(new TableDefinition(work, definition.columns(), definition.constraints())));
            try {
                prepareWorkTable(c, work, definition.name());
                if (relation(c, work) < 0) throw Problem.conflict();
                s.execute("RENAME TABLE " + table(work) + " TO " + table(definition.name()));
            } catch (RuntimeException | SQLException failure) {
                try {
                    s.execute("DROP TABLE IF EXISTS " + table(work));
                } catch (SQLException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }
    }

    public void prepareWorkTable(Connection c, String physical, String registered) throws SQLException {
        if (!managedIds || objectsByDba || !physical.startsWith("appl_work_")
                || !names.businessTable(registered)) throw Problem.denied();
        // Match appl_managed_id and the DBA installer, including for a changed primary key.
        String token = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 13);
        try (var p = c.prepareStatement("""
                SELECT k.column_name, c.data_type, LEFT(SHA2(k.column_name,256),16)
                FROM information_schema.key_column_usage k JOIN information_schema.columns c
                  USING (table_schema,table_name,column_name)
                WHERE k.table_schema=? AND BINARY k.table_name=BINARY ? AND k.constraint_name='PRIMARY'
                """)) {
            p.setString(1, schema());
            p.setString(2, physical);
            try (var rows = p.executeQuery()) {
                if (rows.next()) {
                    String key = rows.getString(1), type = rows.getString(2), hash = rows.getString(3);
                    if (!rows.next()) {
                        rowTriggers(c, physical, registered, key, type, hash + "_" + token);
                        return;
                    }
                }
            }
        }
        try (var s = c.createStatement()) {
            s.execute("CREATE TRIGGER " + table("appl_read_" + token)
                    + " AFTER UPDATE ON " + table(physical) + " FOR EACH ROW BEGIN END");
        }
    }

    public void rowTriggers(Connection c, String physical, String registered, TableInfo.Column pk)
            throws SQLException {
        if (objectsByDba || managedIds) throw Problem.denied();
        rowTriggers(c, physical, registered, pk.name(), pk.nativeType(), null);
    }

    private void rowTriggers(Connection c, String physical, String registered, String column,
            String nativeType, String tag) throws SQLException {
        String key = quote(column);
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
                String invalidate = "DELETE FROM " + names.qualified("log_data","update_undo") + " WHERE table_id IN"
                        + " (SELECT id FROM " + names.qualified("policy_data","table_registry") + " WHERE table_name=" + literal(registered)
                        + ") AND row_stamp=" + keyHash("OLD." + key, nativeType);
                if (tag == null) {
                    attachTrigger(c, s, physical, event, prefix, body);
                    attachTrigger(c, s, physical, event, prefix, invalidate);
                } else {
                    s.execute("CREATE TRIGGER " + table(prefix + tag) + " AFTER " + event + " ON "
                            + table(physical) + " FOR EACH ROW BEGIN " + body + "; " + invalidate + "; END");
                }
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
