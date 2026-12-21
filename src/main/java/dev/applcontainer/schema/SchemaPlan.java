package dev.applcontainer.schema;

import static dev.applcontainer.schema.TableDefinition.*;

import dev.applcontainer.data.Records;
import dev.applcontainer.database.*;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;

/** A metadata-only preview. The same description is used to reconcile committed MySQL DDL. */
final class SchemaPlan {
    record Field(String name, String nativeType, boolean nullable, String defaultHash,
            boolean primary, boolean generated, boolean autoIncrement) {}
    record Shape(List<Field> columns, Map<String, List<String>> uniqueKeys) {}
    record Plan(Shape before, Shape after, String clause, long count, long discarded, boolean clearGrants) {}

    private final Dialect db;
    private final Connection connection;
    private final TableInfo table;

    SchemaPlan(Dialect db, Connection connection, TableInfo table) {
        this.db = db;
        this.connection = connection;
        this.table = table;
    }

    private static String hash(String value) {
        return value == null ? null : Records.digest(value.getBytes(StandardCharsets.UTF_8));
    }

    Shape inspect() throws SQLException {
        var columns = new ArrayList<Field>();
        var keys = new TreeMap<String, List<String>>();
        var types = db instanceof Mysql mysql ? mysql.columnTypes(connection, table.name()) : Map.<String, String>of();
        for (var c : table.columns()) {
            String type = types.getOrDefault(c.name(), c.nativeType().toLowerCase(Locale.ROOT)
                    + (c.length() > 0 && !c.nativeType().equals("text") ? "(" + c.length() + ")" :
                            c.jdbcType() == Types.NUMERIC && c.precision() > 0
                                    ? "(" + c.precision() + "," + c.scale() + ")" : ""));
            String value = db instanceof Mysql mysql ? mysql.readDefault(type, c.defaultValue()) : c.defaultValue();
            columns.add(new Field(c.name(), type, c.nullable(), hash(value),
                    c.primary(), c.generated(), c.autoIncrement()));
        }
        try (var r = connection.getMetaData().getIndexInfo(db.catalog(connection),
                db.mysql() ? null : db.schema(), table.name(), true, false)) {
            while (r.next()) {
                String name = r.getString("INDEX_NAME"), column = r.getString("COLUMN_NAME");
                if (name == null) continue;
                if (column == null || !db.mysql() && r.getString("FILTER_CONDITION") != null)
                    throw Problem.invalid("조건부 또는 표현식 인덱스가 있는 테이블은 DBA에게 요청하세요.");
                keys.computeIfAbsent(name, ignored -> new ArrayList<>()).add(column);
            }
        }
        return new Shape(columns, keys);
    }

    long rowCount() throws SQLException {
        return count("COUNT(*)", "");
    }

    private long count(String expression, String filter) throws SQLException {
        try (var s = connection.createStatement();
                var r = s.executeQuery("SELECT " + expression + " FROM " + db.rows(table.name()) + filter)) {
            r.next();
            return r.getLong(1);
        }
    }

    private void validateKey(Change change) throws SQLException {
        var cols = change.columns();
        if (cols.isEmpty() || new HashSet<>(cols).size() != cols.size())
            throw Problem.invalid("키 컬럼을 확인하세요.");
        cols.forEach(table::column);
        String fields = String.join(",", cols.stream().map(db::quote).toList());
        String defined = String.join(" AND ", cols.stream().map(c -> db.quote(c) + " IS NOT NULL").toList());
        if (change.action() == Action.PRIMARY && count("COUNT(*)", " WHERE NOT (" + defined + ")") > 0)
            throw Problem.invalid("기본 키로 사용할 컬럼에 NULL이 있습니다.");
        try (var s = connection.createStatement();
                var r = s.executeQuery("SELECT 1 FROM " + db.rows(table.name()) + " WHERE " + defined
                        + " GROUP BY " + fields + " HAVING COUNT(*)>1 LIMIT 1")) {
            if (r.next()) throw Problem.invalid("중복된 값이 있어 키를 추가할 수 없습니다.");
        }
    }

    private void validateType(TableInfo.Column old, DataTypeDefinition type, String column) throws SQLException {
        if (count("COUNT(" + column + ")", "") == 0) return;
        if (old.type() == Values.TEXT && (type.kind() == Kind.VARCHAR || type.kind() == Kind.TEXT)) {
            if (type.kind() == Kind.VARCHAR && !type.args().isEmpty()
                    && count("MAX(CHAR_LENGTH(" + column + "))", "") > type.args().getFirst())
                throw Problem.invalid("새 길이보다 긴 값이 있습니다. 데이터를 먼저 수정하세요.");
            if (db.mysql() && type.kind() == Kind.TEXT && count("MAX(OCTET_LENGTH(" + column + "))", "") > 65535)
                throw Problem.invalid("TEXT에 저장할 수 있는 크기를 초과합니다.");
            return;
        }
        if (old.jdbcType() == Types.SMALLINT && type.kind() == Kind.INTEGER
                || (old.jdbcType() == Types.INTEGER || old.jdbcType() == Types.SMALLINT)
                        && type.kind() == Kind.BIGINT) return;
        if ((old.jdbcType() == Types.NUMERIC || old.jdbcType() == Types.DECIMAL)
                && type.kind() == Kind.DECIMAL && !type.args().isEmpty() && old.precision() > 0) {
            int scale = type.args().size() == 2 ? type.args().get(1) : 0;
            if (scale >= old.scale() && type.args().getFirst() - scale >= old.precision() - old.scale()) return;
        }
        throw Problem.invalid("기존 값이 손실될 수 있는 타입 변경입니다. 데이터를 먼저 확인하세요.");
    }

    Plan project(Change change) throws SQLException {
        var before = inspect();
        String column = change.column();
        var action = change.action();
        var old = column == null || action == Action.ADD ? null : table.column(column);
        if (old != null && (old.generated() || old.autoIncrement() && action != Action.RENAME))
            throw Problem.invalid("자동 생성 컬럼은 변경할 수 없습니다.");
        String added = action == Action.ADD ? column : action == Action.RENAME ? change.target() : null;
        if (added != null && table.columns().stream().anyMatch(c -> db.mysql()
                ? added.equalsIgnoreCase(c.name()) : added.equals(c.name())))
            throw Problem.invalid("이미 존재하는 컬럼 이름입니다.");
        long count = rowCount(), discarded = 0;
        if (action == Action.ADD && count > 0 && change.required() && change.value() == null)
            throw Problem.invalid("기존 행에 적용할 기본값이 필요합니다.");
        if (action == Action.DROP) {
            if (before.columns().size() == 1 || before.uniqueKeys().values().stream().anyMatch(k -> k.contains(column)))
                throw Problem.invalid("마지막 컬럼 또는 키에 포함된 컬럼은 삭제할 수 없습니다.");
            discarded = count("COUNT(" + db.quote(column) + ")", "");
        }
        if (action == Action.TYPE) validateType(old, change.type(), db.quote(column));
        if (action == Action.REQUIRED && count("COUNT(*)", " WHERE " + db.quote(column) + " IS NULL") > 0)
            throw Problem.invalid("NULL이 있는 컬럼은 NOT NULL로 변경할 수 없습니다.");
        if (action == Action.NULLABLE && old.primary()) throw Problem.invalid("기본 키는 NULL을 허용하지 않습니다.");

        String drop = action == Action.DROP_KEY ? change.target() : change.replacedConstraint();
        var keys = new TreeMap<String, List<String>>();
        var pk = new ArrayList<>(table.primary().stream().map(TableInfo.Column::name).toList());
        boolean dropsPrimary = false;
        if (drop != null) {
            if (db.mysql() && drop.equalsIgnoreCase("PRIMARY")) drop = "PRIMARY";
            String definition = table.constraints().get(drop);
            if (definition == null || !before.uniqueKeys().containsKey(drop))
                throw Problem.invalid("기본 키 또는 고유 제약 이름을 확인하세요.");
            dropsPrimary = definition.startsWith("PRIMARY");
            if (dropsPrimary) pk.clear();
        }
        if (action == Action.RENAME) pk.replaceAll(n -> n.equals(column) ? change.target() : n);
        for (var key : before.uniqueKeys().entrySet()) {
            if (!key.getKey().equals(drop))
                keys.put(key.getKey(), key.getValue().stream().map(n ->
                        action == Action.RENAME && n.equals(column) ? change.target() : n).toList());
        }
        if (action == Action.PRIMARY || action == Action.UNIQUE) {
            validateKey(change);
            String key = change.target();
            if (action == Action.PRIMARY) {
                if (!pk.isEmpty()) throw Problem.invalid("기존 기본 키를 먼저 확인하세요.");
                pk.addAll(change.columns());
                if (db.mysql()) key = "PRIMARY";
            }
            if (key == null) key = db.mysql() ? change.columns().getFirst() : "(자동 지정)";
            if (keys.putIfAbsent(key, change.columns()) != null)
                throw Problem.invalid("이미 사용 중인 키 이름입니다. 다른 이름을 지정하세요.");
        }
        boolean clear = dropsPrimary || action == Action.PRIMARY || old != null && old.primary()
                && (action == Action.RENAME || action == Action.TYPE);
        if (db instanceof Mysql mysql) mysql.checkAlter(connection, table, clear);
        var fields = new ArrayList<Field>();
        for (var f : before.columns()) {
            boolean match = f.name().equals(column);
            if (match && action == Action.DROP) continue;
            String name = match && action == Action.RENAME ? change.target() : f.name();
            String type = match && action == Action.TYPE ? type(change.type()) : f.nativeType();
            boolean nullable = match && (action == Action.NULLABLE || action == Action.REQUIRED)
                    ? action == Action.NULLABLE : f.nullable();
            String value = match && (action == Action.DEFAULT || action == Action.DROP_DEFAULT)
                    ? defaultHash(type, change.value()) : f.defaultHash();
            fields.add(new Field(name, type, nullable && !pk.contains(name), value, pk.contains(name),
                    f.generated(), f.autoIncrement()));
        }
        if (action == Action.ADD) {
            String type = type(change.type());
            fields.add(new Field(column, type, !change.required(), defaultHash(type, change.value()), false, false, false));
        }
        var after = new Shape(fields, keys);
        if (before.equals(after)) throw Problem.invalid("현재 구조와 동일합니다.");
        String clause = db instanceof Mysql mysql ? mysql.alterClause(connection, table, change)
                : change.clause(db, drop);
        return new Plan(before, after, clause, count, discarded, clear);
    }

    private String type(DataTypeDefinition type) {
        return db instanceof Mysql mysql ? mysql.storageType(type) : db.type(type);
    }

    private String defaultHash(String type, String value) {
        return hash(db instanceof Mysql mysql ? mysql.storedDefault(type, value) : value);
    }
}
