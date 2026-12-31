package dev.applcontainer.data;

import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.*;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Repository;

import java.sql.*;
import java.util.*;
import java.util.stream.Collectors;

@Repository
public class DataRepository {
    private final Dialect d;

    public DataRepository(Dialect d) {
        this.d = d;
    }

    public void lockForRead(Connection c, String name, long relation) throws SQLException {
        try (var statement = c.createStatement()) {
            statement.executeQuery("SELECT * FROM " + d.rows(name) + " WHERE 1=0").close();
        }
        if (d.relation(c, name) != relation) throw Problem.conflict();
    }

    List<Map<String, String>> page(Connection c, TableInfo t, int limit, int offset)
            throws SQLException {
        String order =
                t.primary().isEmpty()
                        ? ""
                        : " ORDER BY "
                                + t.primary().stream()
                                        .map(k -> d.quote(k.name()))
                                        .collect(Collectors.joining(","));
        try (var p = c.prepareStatement("SELECT * FROM " + d.rows(t.name()) + order + d.page())) {
            p.setInt(1, limit);
            p.setInt(2, offset);
            try (var r = p.executeQuery()) {
                var rows = new ArrayList<Map<String, String>>();
                var columns = columnNames(r);
                while (r.next()) rows.add(values(r, columns));
                return rows;
            }
        }
    }

    // A permitted row may be outside the current grid page and still be reachable by SQL.
    boolean hasEditableRow(Connection c, TableInfo table, Access.Policy policy) throws SQLException {
        if (policy.mode() == Access.EditMode.ROW) {
            String prefix = Records.keyPrefix(table.primary().getFirst());
            return policy.assignedKeys().stream().anyMatch(key -> key.startsWith(prefix));
        }
        var expected = new LinkedHashMap<String, String>();
        for (var mapping : policy.mappings())
            expected.put(mapping.column(), policy.attributes().get(mapping.attribute()));
        if (!policy.permits(table, expected)) return false;
        String conditions = expected.keySet().stream()
                .map(name -> d.exact(d.quote(name)))
                .collect(Collectors.joining(" AND "));
        try (var p = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM " + d.rows(table.name())
                + " WHERE " + conditions + ")")) {
            int index = 1;
            for (String value : expected.values()) p.setString(index++, value);
            try (var r = p.executeQuery()) {
                r.next();
                return r.getBoolean(1);
            }
        }
    }

    List<Map<String, String>> matching(Connection c, TableInfo table, TableInfo.Column condition,
            String value, int limit, boolean lock) throws SQLException {
        var pk = table.primary().getFirst();
        String sql = "SELECT * FROM " + d.rows(table.name()) + " WHERE " + d.quote(condition.name())
                + "=? ORDER BY " + d.quote(pk.name()) + " LIMIT ?" + (lock ? d.lock() : "");
        try (var p = c.prepareStatement(sql)) {
            p.setObject(1, condition.bind(value));
            p.setInt(2, limit + 1);
            try (var r = p.executeQuery()) {
                var rows = new ArrayList<Map<String, String>>();
                while (r.next()) {
                    if (rows.size() == limit) {
                        if (lock) throw Problem.conflict();
                        throw Problem.invalid("한 번에 " + limit + "행까지 변경할 수 있습니다. 조건을 좁히세요.");
                    }
                    rows.add(values(r));
                }
                return rows;
            }
        }
    }

    public Map<String, String> locked(Connection c, TableInfo t, String key) throws SQLException {
        return lockRow(c, t, key, d.lock());
    }

    // A grant only needs a stable row. MySQL FOR UPDATE also requires a write or LOCK TABLES privilege.
    public Map<String, String> forGrant(Connection c, TableInfo t, String key) throws SQLException {
        return lockRow(c, t, key, " FOR SHARE");
    }

    private Map<String, String> lockRow(Connection c, TableInfo t, String key, String lock) throws SQLException {
        var pk = t.primary().getFirst();
        if (key == null) throw Problem.invalid("Primary Key가 필요합니다.");
        try (var p =
                c.prepareStatement(
                        "SELECT * FROM "
                                + d.rows(t.name())
                                + " WHERE "
                                + d.quote(pk.name())
                                + "=?"
                                + lock)) {
            p.setObject(1, pk.bind(key));
            try (var r = p.executeQuery()) {
                if (!r.next()) throw Problem.conflict();
                return values(r);
            }
        }
    }

    private String[] columnNames(ResultSet r) throws SQLException {
        var metadata = r.getMetaData();
        var names = new String[metadata.getColumnCount()];
        for (int i = 0; i < names.length; i++) names[i] = metadata.getColumnName(i + 1);
        return names;
    }

    private Map<String, String> values(ResultSet r) throws SQLException {
        return values(r, columnNames(r));
    }

    private Map<String, String> values(ResultSet r, String[] columns) throws SQLException {
        var data = LinkedHashMap.<String, String>newLinkedHashMap(columns.length);
        for (int i = 0; i < columns.length; i++) data.put(columns[i], Values.read(r, i + 1));
        return data;
    }

    List<Object> bindInputs(TableInfo t, Map<String, String> input, boolean insert) {
        if (input == null || !insert && input.isEmpty()) throw Problem.invalid("변경할 값을 입력하세요.");
        var args = new ArrayList<Object>();
        for (var entry : input.entrySet()) {
            var col = t.column(entry.getKey());
            if (!col.editable()
                    && !(insert && col.primary() && !col.generated() && !col.autoIncrement()))
                throw Problem.invalid("입력할 수 없는 컬럼입니다.");
            args.add(col.bind(entry.getValue()));
        }
        if (insert) {
            for (var col : t.columns())
                if (!col.generated()
                        && !col.autoIncrement()
                        && !col.nullable()
                        && col.defaultValue() == null
                        && !input.containsKey(col.name())) throw Problem.invalid("필수 컬럼을 입력하세요.");
        }
        return args;
    }

    public Map<String, String> write(
            Connection c, TableInfo t, String key, Map<String, String> input, boolean insert)
            throws SQLException {
        var args = bindInputs(t, input, insert);
        var names = input.keySet().stream().map(d::quote).toList();
        String sql;
        if (insert) {
            String fields =
                    names.isEmpty()
                            ? (d.mysql() ? " () VALUES ()" : " DEFAULT VALUES")
                            : " ("
                                    + String.join(",", names)
                                    + ") VALUES ("
                                    + String.join(",", Collections.nCopies(names.size(), "?"))
                                    + ")";
            sql = "INSERT INTO " + d.table(t.name()) + fields;
        } else {
            var pk = t.primary().getFirst();
            args.add(pk.bind(key));
            sql =
                    "UPDATE "
                            + d.rows(t.name())
                            + " SET "
                            + String.join("=?,", names)
                            + "=? WHERE "
                            + d.quote(pk.name())
                            + "=?";
        }
        if (d.mysql()) {
            if (!insert && d instanceof Mysql mysql) mysql.invalidateRow(c, t, key, false);
            try (var p = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (int i = 0; i < args.size(); i++) p.setObject(i + 1, args.get(i));
                p.executeUpdate();
                if (insert) {
                    var pk = t.primary().getFirst();
                    key = input.get(pk.name());
                    if (pk.autoIncrement())
                        try (var keys = p.getGeneratedKeys()) {
                            if (!keys.next()) throw Problem.conflict();
                            key = keys.getString(1);
                        }
                }
                return locked(c, t, key);
            }
        }
        try (var p = c.prepareStatement(sql + d.returning())) {
            for (int i = 0; i < args.size(); i++) p.setObject(i + 1, args.get(i));
            try (var r = p.executeQuery()) {
                if (!r.next()) throw Problem.conflict();
                return values(r);
            }
        }
    }

    List<Map<String, String>> insertBatch(Connection c, TableInfo table, List<ExcelRows.Input> rows)
            throws SQLException {
        var saved = new ArrayList<Map<String, String>>();
        if (d.mysql()) {
            for (var row : rows) {
                try {
                    saved.add(write(c, table, null, row.values(), true));
                } catch (SQLException ex) {
                    if (ex.getSQLState() == null || !ex.getSQLState().startsWith("23")) throw ex;
                    throw new ExcelRows.Invalid(
                            List.of(
                                    new ExcelRows.Issue(
                                            row.number(),
                                            String.join(", ", row.values().keySet()),
                                            null,
                                            null,
                                            null,
                                            "DB 제약조건을 확인하세요 (" + ex.getSQLState() + ").")), ex);
                }
            }
            return saved;
        }
        for (int start = 0; start < rows.size(); ) {
            var names = List.copyOf(rows.get(start).values().keySet());
            int end = start + 1;
            while (end < rows.size()
                    && end - start < 128
                    && rows.get(end).values().keySet().equals(rows.get(start).values().keySet()))
                end++;
            var batch = rows.subList(start, end);
            String sql =
                    "INSERT INTO "
                            + d.table(table.name())
                            + " ("
                            + String.join(",", names.stream().map(d::quote).toList())
                            + ") VALUES ("
                            + String.join(",", Collections.nCopies(names.size(), "?"))
                            + ")";
            var mark = c.setSavepoint();
            try (var insert = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (var row : batch) {
                    for (int i = 0; i < names.size(); i++)
                        insert.setObject(
                                i + 1,
                                table.column(names.get(i)).bind(row.values().get(names.get(i))));
                    insert.addBatch();
                }
                insert.executeBatch();
                int count = 0;
                try (var r = insert.getGeneratedKeys()) {
                    while (r.next()) {
                        saved.add(values(r));
                        count++;
                    }
                }
                if (count != batch.size()) throw Problem.conflict();
            } catch (SQLException failure) {
                c.rollback(mark);
                if (failure.getSQLState() == null || !failure.getSQLState().startsWith("23"))
                    throw failure;
                var issues = new ArrayList<ExcelRows.Issue>();
                for (var row : batch) {
                    var one = c.setSavepoint();
                    try {
                        write(c, table, null, row.values(), true);
                    } catch (SQLException invalid) {
                        c.rollback(one);
                        issues.add(
                                new ExcelRows.Issue(
                                        row.number(),
                                        String.join(", ", names),
                                        null,
                                        null,
                                        null,
                                        "DB 제약조건을 확인하세요 (" + invalid.getSQLState() + ")."));
                    }
                    c.releaseSavepoint(one);
                }
                if (issues.isEmpty()) throw failure;
                throw new ExcelRows.Invalid(issues, failure);
            }
            c.releaseSavepoint(mark);
            start = end;
        }
        return saved;
    }

    void checkDeletion(Connection c, TableInfo table, List<Map<String, String>> rows) throws SQLException {
        // A receipt includes only this table. Never silently change dependent rows.
        try (var keys = c.getMetaData().getExportedKeys(d.catalog(c), d.mysql() ? null : d.schema(), table.name())) {
            while (keys.next()) {
                int rule = keys.getShort("DELETE_RULE");
                if (rule == DatabaseMetaData.importedKeyCascade || rule == DatabaseMetaData.importedKeySetNull
                        || rule == DatabaseMetaData.importedKeySetDefault)
                    throw Problem.invalid("삭제 시 다른 행도 변경되는 외래 키가 있어 삭제할 수 없습니다.");
            }
        }
        for (var column : table.columns()) {
            if (column.generated() && !column.autoIncrement()) continue;
            if (column.type() == Values.OTHER)
                throw Problem.invalid("원래 값으로 복원할 수 없는 컬럼이 있어 삭제할 수 없습니다.");
            for (var row : rows) {
                if (!row.containsKey(column.name())) throw Problem.conflict();
                String value = row.get(column.name());
                if (d.mysql() && column.autoIncrement() && "0".equals(value))
                    throw Problem.invalid("자동 증가 값이 0인 행은 원래 키로 복원할 수 없습니다.");
                column.bind(value);
            }
        }
    }

    // Only a verified deletion receipt may supply identity values. Never update an existing row.
    Map<String, String> restore(Connection c, TableInfo table, Map<String, String> before) throws SQLException {
        var columns = table.columns().stream().filter(col -> !col.generated() || col.autoIncrement()).toList();
        String names = columns.stream().map(col -> d.quote(col.name())).collect(Collectors.joining(","));
        String override = !d.mysql() && columns.stream().anyMatch(TableInfo.Column::autoIncrement)
                ? " OVERRIDING SYSTEM VALUE" : "";
        String sql = "INSERT INTO " + d.table(table.name()) + " (" + names + ")" + override
                + " VALUES (" + String.join(",", Collections.nCopies(columns.size(), "?")) + ")";
        try (var p = c.prepareStatement(sql)) {
            int index = 1;
            for (var col : columns) p.setObject(index++, col.bind(before.get(col.name())));
            if (p.executeUpdate() != 1) throw Problem.conflict();
        } catch (SQLException failure) {
            if (failure.getSQLState() == null || !failure.getSQLState().startsWith("23")) throw failure;
            var conflict = new Problem(org.springframework.http.HttpStatus.CONFLICT,
                    "기본 키, 고유 키 또는 참조 제약조건과 충돌해 전체 복원을 취소했습니다.");
            conflict.initCause(failure);
            throw conflict;
        }
        return locked(c, table, before.get(table.primary().getFirst().name()));
    }

    void delete(Connection c, TableInfo t, String key) throws SQLException {
        var pk = t.primary().getFirst();
        if (d instanceof Mysql mysql) mysql.invalidateRow(c, t, key, true);
        try (var p =
                c.prepareStatement(
                        "DELETE FROM "
                                + d.rows(t.name())
                                + " WHERE "
                                + d.quote(pk.name())
                                + "=?")) {
            p.setObject(1, pk.bind(key));
            if (p.executeUpdate() != 1) throw Problem.conflict();
        }
    }
}
