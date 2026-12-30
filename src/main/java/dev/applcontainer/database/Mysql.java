package dev.applcontainer.database;

import dev.applcontainer.audit.EventContext;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.schema.TableDefinition;
import dev.applcontainer.schema.TableDefinition.Action;
import dev.applcontainer.schema.TableDefinition.TableOption;
import dev.applcontainer.web.Problem;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class Mysql extends SqlDialect {
    // Existing trigger identities use at most 52 bits. Stay within exact JSON integers.
    private static final long WAS_ID = 1L << 52;
    private static final java.util.regex.Pattern MARKER =
            java.util.regex.Pattern.compile("(?:^| )\\[appl:([1][0-9a-f]{13})\\]\\z");
    private final boolean objectsByDba;
    private final boolean was;
    private final String identityFunction;

    public Mysql(SchemaNames names) {
        this(names, false, false, "physical_id");
    }

    private Mysql(SchemaNames names, boolean objectsByDba, boolean was, String identityFunction) {
        super(names);
        this.objectsByDba = objectsByDba;
        this.was = was;
        this.identityFunction = identityFunction;
    }

    public boolean wasManaged() {
        return was;
    }

    public boolean marked(long relation) {
        return was && relation >= WAS_ID;
    }

    // The installed identifier function determines how registry IDs are verified.
    // Never change an existing registry's ID scheme based on the selected logins.
    static Mysql external(Stores.Store ddl, boolean objectsByDba, boolean was) {
        if (was) {
            boolean legacy = ddl.statement("SELECT EXISTS(SELECT 1 FROM {policies}.table_registry WHERE relation_id<?)")
                    .param(WAS_ID).query(Boolean.class).single();
            if (!legacy) return new Mysql(ddl.names(), false, true, null);
        } else if (ddl.statement("SELECT EXISTS(SELECT 1 FROM {policies}.table_registry WHERE relation_id>=?)")
                .param(WAS_ID).query(Boolean.class).single()) {
            throw new IllegalStateException("WAS-managed tables require DB_USE_TRIGGERS=false");
        }
        var functions = ddl.sql().sql("""
                        SELECT LOWER(routine_name) FROM information_schema.routines
                        WHERE routine_schema=? AND routine_type='FUNCTION'
                          AND routine_name IN ('physical_id','appl_managed_id')
                        """).param(ddl.names().tables()).query(String.class).list();
        if (functions.size() != 1)
            throw new IllegalStateException("Check MySQL table identity function and DDL login EXECUTE privilege");
        return new Mysql(ddl.names(), objectsByDba, was, functions.getFirst());
    }

    public boolean managedIds() {
        return "appl_managed_id".equals(identityFunction);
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
        if (was) {
            var marker = MARKER.matcher(comment(c, name));
            if (marker.find()) return Long.parseLong(marker.group(1), 16);
            if (identityFunction == null) return structureId(c, name);
        }
        try (var p = c.prepareStatement("SELECT COALESCE(" + names.qualified("policy_data", identityFunction) + "(?),-1)")) {
            p.setString(1, name);
            try (var r = p.executeQuery()) {
                long id = r.next() ? r.getLong(1) : -1;
                return was && id < 0 ? structureId(c, name) : id;
            }
        }
    }

    public Map<String, Long> relations(JdbcClient sql, List<String> tables) {
        var ids = new HashMap<String, Long>();
        var unmarked = new ArrayList<String>();
        String identity = identityFunction == null ? "-1"
                : "COALESCE(" + names.qualified("policy_data", identityFunction) + "(table_name),-1)";
        sql.sql("SELECT table_name,table_comment," + identity + " FROM information_schema.tables"
                        + " WHERE BINARY table_schema=BINARY :schema AND BINARY table_name IN (:tables)"
                        + " AND table_type='BASE TABLE'" + (was ? " AND engine='InnoDB'" : ""))
                .param("schema", schema()).param("tables", tables)
                .query(r -> {
                    String name = r.getString(1);
                    long id = r.getLong(3);
                    if (was) {
                        var marker = MARKER.matcher(r.getString(2));
                        if (marker.find()) id = Long.parseLong(marker.group(1), 16);
                        else if (id < 0) unmarked.add(name);
                    }
                    if (id >= 0) ids.put(name, id);
                });
        // Unmarked WAS-managed tables use the same ordered column signature as relation().
        if (!unmarked.isEmpty()) {
            var shapes = new HashMap<String, StringBuilder>();
            sql.sql("""
                    SELECT column_name,column_type,is_nullable,column_key,extra,table_name
                      FROM information_schema.columns
                     WHERE BINARY table_schema=BINARY :schema AND BINARY table_name IN (:tables)
                     ORDER BY table_name,ordinal_position
                    """).param("schema", schema()).param("tables", unmarked)
                    .query(r -> {
                        var shape = shapes.computeIfAbsent(r.getString(6), this::structure);
                        appendColumn(shape, r);
                    });
            shapes.forEach((name, shape) -> ids.put(name, structureId(shape)));
        }
        return ids;
    }

    private String comment(Connection c, String name) throws SQLException {
        try (var p = c.prepareStatement("SELECT table_comment FROM information_schema.tables"
                + " WHERE table_schema=? AND BINARY table_name=BINARY ? AND table_type='BASE TABLE' AND engine='InnoDB'")) {
            p.setString(1, schema());
            p.setString(2, name);
            try (var r = p.executeQuery()) {
                if (!r.next()) throw Problem.invalid("업무 스키마의 InnoDB 테이블을 확인하세요.");
                return r.getString(1);
            }
        }
    }

    public java.util.Set<String> innodbTables(Connection c) throws SQLException {
        var tables = new java.util.HashSet<String>();
        try (var p = c.prepareStatement("SELECT table_name FROM information_schema.tables"
                + " WHERE table_schema=? AND table_type='BASE TABLE' AND engine='InnoDB'")) {
            p.setString(1, schema());
            try (var r = p.executeQuery()) {
                while (r.next()) tables.add(r.getString(1));
            }
        }
        return tables;
    }

    // Keep reading existing markers, but never modify the DBA's table comment on registration.
    private StringBuilder structure(String name) {
        return new StringBuilder(schema()).append('.').append(name);
    }

    private long structureId(Connection c, String name) throws SQLException {
        var shape = structure(name);
        try (var p = c.prepareStatement("""
                SELECT column_name,column_type,is_nullable,column_key,extra
                  FROM information_schema.columns WHERE table_schema=? AND BINARY table_name=BINARY ?
                 ORDER BY ordinal_position
                """)) {
            p.setString(1, schema());
            p.setString(2, name);
            try (var r = p.executeQuery()) {
                if (!r.next()) throw Problem.conflict();
                do {
                    appendColumn(shape, r);
                } while (r.next());
            }
        }
        return structureId(shape);
    }

    private void appendColumn(StringBuilder shape, ResultSet r) throws SQLException {
        for (int i = 1; i <= 5; i++) shape.append((char) 0).append(r.getString(i));
    }

    private long structureId(StringBuilder shape) {
        String hash = dev.applcontainer.data.Records.digest(shape.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return WAS_ID | Long.parseLong(hash.substring(0, 13), 16);
    }

    public void prepareRegistration(Connection c, String name, Stores.Store crud, Stores.Store reader)
            throws SQLException {
        try (var p = c.prepareStatement("SELECT relation_id FROM " + names.qualified("policy_data", "table_registry")
                + " WHERE table_name=?")) {
            p.setString(1, name);
            try (var r = p.executeQuery()) {
                if (r.next()) {
                    if (r.getLong(1) != relation(c, name)) throw Problem.conflict();
                    return;
                }
            }
        }
        verifyAccess(c, name, crud, reader);
        EventContext.stage("REFERENCE_CHECK");
        checkRowReferences(c, name);
        checkNoTriggers(c, name);
    }

    public void checkAlter(Connection c, TableInfo table, boolean changesKey) throws SQLException {
        checkRowReferences(c, table.name());
        if (marked(table.relation())) {
            checkNoTriggers(c, table.name());
            return;
        }
        if (changesKey)
            throw Problem.invalid("기존 트리거가 참조하는 기본 키 변경은 DBA에게 요청하세요.");
        // The legacy identity function validates its own hooks. Refuse additional dependencies.
        try (var p = c.prepareStatement("""
                SELECT trigger_name,definer=CURRENT_USER() FROM information_schema.triggers
                WHERE event_object_schema=? AND BINARY event_object_table=BINARY ?
                """)) {
            p.setString(1, schema());
            p.setString(2, table.name());
            try (var rows = p.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    count++;
                    if (!managedIds() && (!rows.getBoolean(2)
                            || !rows.getString(1).matches("appl_(delete|update)_[a-f0-9]{32}")))
                        throw Problem.invalid("외부 트리거가 있는 테이블은 DBA에게 요청하세요.");
                }
                if (managedIds() && count != (table.primary().size() == 1 ? 2 : 1))
                    throw Problem.invalid("등록용 트리거와 조회 권한을 확인하세요.");
            }
        }
    }

    private void checkNoTriggers(Connection c, String name) throws SQLException {
        try (var p = c.prepareStatement("SELECT 1 FROM information_schema.triggers"
                + " WHERE event_object_schema=? AND BINARY event_object_table=BINARY ? LIMIT 1")) {
            p.setString(1, schema());
            p.setString(2, name);
            try (var r = p.executeQuery()) {
                if (r.next()) throw Problem.invalid("트리거가 연결된 테이블은 DBA와 확인하세요.");
            }
        }
    }

    // The caller locked the row and verified its identity. Use that same transaction, including
    // for bulk updates and undo. Deleting the old proof also detects a later return to the same value.
    public void invalidateRow(Connection c, TableInfo t, String key, boolean deleted) throws SQLException {
        if (!marked(t.relation())) return;
        var pk = t.primary().getFirst();
        String registered = " WHERE table_id=(SELECT id FROM " + names.qualified("policy_data", "table_registry")
                + " WHERE table_name=? AND relation_id=?) AND ";
        String row = " FROM " + table(t.name()) + " WHERE " + quote(pk.name()) + "=?)";
        String undo = "DELETE FROM " + names.qualified("log_data", "update_undo") + registered
                + "row_stamp=(SELECT " + undoStamp(pk) + row;
        String grants = "DELETE FROM " + names.qualified("policy_data", "row_edit_grants") + registered
                + "db_key=(SELECT CAST(" + quote(pk.name()) + " AS BINARY)" + row;
        for (String sql : deleted ? java.util.List.of(undo, grants) : java.util.List.of(undo)) {
            try (var p = c.prepareStatement(sql)) {
                p.setString(1, t.name());
                p.setLong(2, t.relation());
                p.setObject(3, pk.bind(key));
                p.executeUpdate();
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

    public boolean missingTable(Connection c, String name) throws SQLException {
        // A missing metadata row could also mean insufficient privileges.
        try {
            lockRegistration(c, name);
            return false;
        } catch (SQLException failure) {
            if (failure.getErrorCode() == 1146 && "42S02".equals(failure.getSQLState())) return true;
            throw failure;
        }
    }

    public void verifyAccess(Connection c, String name, Stores.Store crud, Stores.Store reader)
            throws SQLException {
        if (!names.businessTable(name)) throw Problem.denied();
        // Probe the effective privileges of each login, including its default roles.
        // Do not change active roles or evaluate grants using the DDL account.
        for (var store : java.util.List.of(crud, reader)) {
            EventContext.stage(store == crud ? "TABLE_ACCESS_CRUD" : "TABLE_ACCESS_QUERY");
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
        String sql = was ? """
                SELECT EXISTS(SELECT 1 FROM information_schema.key_column_usage
                    WHERE (table_schema=? AND table_name=? AND referenced_table_name IS NOT NULL)
                       OR (referenced_table_schema=? AND referenced_table_name=?))
                """ : "SELECT " + names.qualified("policy_data","has_foreign_keys") + "(?)";
        try (var p = c.prepareStatement(sql)) {
            if (was) {
                p.setString(1, schema());
                p.setString(2, name);
                p.setString(3, schema());
                p.setString(4, name);
            } else p.setString(1, name);
            try (var r = p.executeQuery()) {
                r.next();
                if (r.getBoolean(1))
                    throw Problem.invalid("외래 키가 있는 MySQL 테이블은 DBA가 별도로 관리해야 합니다.");
            }
        }
    }

    @Override
    String inlineComment(String value) {
        if (value.codePointCount(0, value.length()) > 1024)
            throw Problem.invalid("MySQL 컬럼 설명은 1,024자까지 입력할 수 있습니다.");
        return " COMMENT " + literal(value);
    }

    @Override
    public String create(TableDefinition definition) {
        var options = definition.options();
        return super.create(definition) + " ENGINE=InnoDB"
                + (options.contains(TableOption.UTF8MB4) ? " DEFAULT CHARSET=utf8mb4" : "")
                + (options.contains(TableOption.UTF8MB4_UNICODE_CI) ? " COLLATE=utf8mb4_unicode_ci" : "");
    }

    @Override
    public void createBusinessTable(Connection c, TableDefinition definition) throws SQLException {
        if (objectsByDba) throw Problem.denied();
        try (var s = c.createStatement()) {
            s.execute(create(definition));
        }
        if (!was && managedIds()) attachTriggers(c, definition.name());
    }

    private void attachTriggers(Connection c, String physical) throws SQLException {
        String registered = physical;
        if (was || !managedIds() || objectsByDba || !names.businessTable(registered)) throw Problem.denied();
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
        } catch (SQLException failure) {
            EventContext.stage("ROW_TRIGGERS");
            throw failure;
        }
    }

    public void rowTriggers(Connection c, String physical, String registered, TableInfo.Column pk)
            throws SQLException {
        if (was || objectsByDba || managedIds()) throw Problem.denied();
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
        } catch (SQLException failure) {
            EventContext.stage("ROW_TRIGGERS");
            throw failure;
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

    // Connector/J may report DEFAULT_GENERATED (e.g. a TEXT literal) as a generated column.
    public boolean computed(Connection c, String table, String column) throws SQLException {
        try (var p = c.prepareStatement("""
                SELECT generation_expression FROM information_schema.columns
                WHERE table_schema=? AND BINARY table_name=BINARY ? AND column_name=?
                """)) {
            p.setString(1, schema());
            p.setString(2, table);
            p.setString(3, column);
            try (var r = p.executeQuery()) {
                if (!r.next()) throw Problem.conflict();
                String expression = r.getString(1);
                return expression != null && !expression.isEmpty();
            }
        }
    }

    public Map<String, String> columnTypes(Connection c, String table) throws SQLException {
        var types = new LinkedHashMap<String, String>();
        try (var p = c.prepareStatement("""
                SELECT column_name,column_type FROM information_schema.columns
                WHERE table_schema=? AND BINARY table_name=BINARY ?
                """)) {
            p.setString(1, schema());
            p.setString(2, table);
            try (var rows = p.executeQuery()) {
                while (rows.next()) types.put(rows.getString(1), rows.getString(2));
            }
        }
        return types;
    }

    public String storageType(TableDefinition.DataTypeDefinition type) {
        var args = type.args();
        return switch (type.kind()) {
            case BOOLEAN -> "tinyint(1)";
            case INTEGER -> "int";
            case REAL, DOUBLE_PRECISION -> "double";
            case CHAR -> args.isEmpty() ? "char(1)" : type(type).toLowerCase(Locale.ROOT);
            case DECIMAL -> "decimal(" + (args.isEmpty() ? 10 : args.getFirst())
                    + "," + (args.size() == 2 ? args.get(1) : 0) + ")";
            default -> type(type).toLowerCase(Locale.ROOT);
        };
    }

    public String readDefault(String type, String stored) {
        if (stored == null || !type.endsWith("text")) return stored;
        // Connector/J exposes literal TEXT defaults as a character-set annotated expression.
        String value = stored.replaceFirst("^_[A-Za-z0-9]+", "").replace("\\'", "'");
        if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'"))
            return value.substring(1, value.length() - 1).replace("''", "'");
        return stored;
    }

    public String storedDefault(String type, String value) {
        if (value == null) return null;
        if (type.equals("tinyint(1)")) return columnDefault(value, true, false).replace("'", "");
        if (type.endsWith("text")) return value;
        if (type.equals("datetime(6)")) {
            try {
                var date = java.time.LocalDateTime.parse(value.replace(' ', 'T'));
                if (date.getNano() % 1000 != 0) throw Problem.invalid("초는 소수점 6자리까지 지정하세요.");
                return date.format(java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS"));
            } catch (java.time.DateTimeException invalid) {
                throw Problem.invalid("날짜와 시간 기본값을 확인하세요.");
            }
        }
        if (type.matches("(smallint|int|bigint|decimal.*|double)")) {
            try {
                var number = new java.math.BigDecimal(value);
                if (type.startsWith("decimal("))
                    return number.setScale(Integer.parseInt(type.substring(type.indexOf(',') + 1, type.length() - 1))).toPlainString();
                return number.stripTrailingZeros().toPlainString();
            } catch (IllegalArgumentException | ArithmeticException error) {
                throw Problem.invalid("숫자 기본값과 소수 자릿수를 확인하세요.");
            }
        }
        return value;
    }

    public String alterClause(Connection c, TableInfo before, TableDefinition.Change change)
            throws SQLException {
        String column = change.column() == null ? "" : this.quote(change.column());
        return switch (change.action()) {
            case TYPE, REQUIRED, NULLABLE -> {
                var col = before.column(change.column());
                try (var p =
                        c.prepareStatement(
                                """
                                SELECT column_type,extra,column_comment,collation_name FROM information_schema.columns
                                WHERE table_schema=? AND table_name=? AND column_name=?
                                """)) {
                    p.setString(1, this.schema());
                    p.setString(2, before.name());
                    p.setString(3, col.name());
                    try (var r = p.executeQuery()) {
                        if (!r.next()) throw Problem.conflict();
                        String nativeType = r.getString(1),
                                extra = r.getString(2),
                                collation = r.getString(4);
                        if (!nativeType.matches("[a-z]+(\\([0-9]+(,[0-9]+)?\\))?( unsigned)?")
                                || !(extra.isEmpty() || extra.equals("auto_increment"))
                                || collation != null && !collation.matches("[a-zA-Z0-9_]+"))
                            throw Problem.invalid("이 컬럼의 추가 속성은 구조 변경을 지원하지 않습니다.");
                        boolean nullable =
                                change.action() == Action.NULLABLE
                                        || change.action() == Action.TYPE && col.nullable();
                        yield "MODIFY COLUMN "
                                + column
                                + " "
                                + (change.action() == Action.TYPE
                                        ? this.type(change.type())
                                        : nativeType)
                                + (collation != null && (change.action() != Action.TYPE || java.util.Set.of(TableDefinition.Kind.VARCHAR, TableDefinition.Kind.CHAR, TableDefinition.Kind.TEXT).contains(change.type().kind()))
                                        ? " COLLATE " + collation
                                        : "")
                                + (nullable ? " NULL" : " NOT NULL")
                                + (col.defaultValue() == null
                                        ? ""
                                        : " DEFAULT " + this.literal(col.defaultValue()))
                                + (col.autoIncrement() ? " AUTO_INCREMENT" : "")
                                + " COMMENT "
                                + this.literal(r.getString(3));
                    }
                }
            }
            case DEFAULT -> {
                var col = before.column(change.column());
                yield "ALTER COLUMN "
                        + column
                        + " SET DEFAULT "
                        + this.columnDefault(
                                change.value(),
                                col.type() == Values.BOOLEAN,
                                col.nativeType().toLowerCase(Locale.ROOT).endsWith("text"));
            }
            case DROP -> "DROP COLUMN " + column;
            case DROP_KEY -> dropKey(before, change.target());
            case PRIMARY, UNIQUE ->
                    (change.replacedConstraint() == null
                                    ? ""
                                    : dropKey(before, change.replacedConstraint()) + ", ")
                            + "ADD "
                            + (change.action() == Action.PRIMARY
                                    ? "PRIMARY KEY"
                                    : "UNIQUE "
                                            + (change.target() == null
                                                    ? ""
                                                    : this.quote(change.target())))
                            + " ("
                            + String.join(",", change.columns().stream().map(this::quote).toList())
                            + ")";
            default -> change.clause(this, change.target());
        };
    }

    private String dropKey(TableInfo before, String key) {
        if (!before.constraints().containsKey(key)
                && !("PRIMARY".equalsIgnoreCase(key)
                        && before.constraints().containsKey("PRIMARY")))
            throw Problem.invalid("키 이름을 확인하세요.");
        return "PRIMARY".equalsIgnoreCase(key) ? "DROP PRIMARY KEY" : "DROP INDEX " + this.quote(key);
    }
}
