package dev.applcontainer.data;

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
                while (r.next()) rows.add(values(r));
                return rows;
            }
        }
    }

    public Map<String, String> locked(Connection c, TableInfo t, String key) throws SQLException {
        var pk = t.primary().getFirst();
        if (key == null) throw Problem.invalid("Primary Key가 필요합니다.");
        try (var p =
                c.prepareStatement(
                        "SELECT * FROM "
                                + d.rows(t.name())
                                + " WHERE "
                                + d.quote(pk.name())
                                + "=?"
                                + d.lock())) {
            p.setObject(1, pk.bind(key));
            try (var r = p.executeQuery()) {
                if (!r.next()) throw Problem.conflict();
                return values(r);
            }
        }
    }

    private Map<String, String> values(ResultSet r) throws SQLException {
        var data = new LinkedHashMap<String, String>();
        for (int i = 1; i <= r.getMetaData().getColumnCount(); i++)
            data.put(r.getMetaData().getColumnName(i), Values.read(r, i));
        return data;
    }

    public Map<String, String> write(
            Connection c, TableInfo t, String key, Map<String, String> input, boolean insert)
            throws SQLException {
        if (input == null || !insert && input.isEmpty()) throw Problem.invalid("변경할 값을 입력하세요.");
        var names = new ArrayList<String>();
        var args = new ArrayList<Object>();
        for (var entry : input.entrySet()) {
            var col = t.column(entry.getKey());
            if (!col.editable()
                    && !(insert && col.primary() && !col.generated() && !col.autoIncrement()))
                throw Problem.invalid("입력할 수 없는 컬럼입니다.");
            args.add(col.bind(entry.getValue()));
            names.add(d.quote(col.name()));
        }
        String sql;
        if (insert) {
            for (var col : t.columns())
                if (!col.generated()
                        && !col.autoIncrement()
                        && !col.nullable()
                        && col.defaultValue() == null
                        && !input.containsKey(col.name())) throw Problem.invalid("필수 컬럼을 입력하세요.");
            String fields =
                    names.isEmpty()
                            ? " DEFAULT VALUES"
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
                throw new ExcelRows.Invalid(issues);
            }
            c.releaseSavepoint(mark);
            start = end;
        }
        return saved;
    }

    void delete(Connection c, TableInfo t, String key) throws SQLException {
        var pk = t.primary().getFirst();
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
