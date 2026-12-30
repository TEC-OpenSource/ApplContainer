package dev.applcontainer.metadata;

import dev.applcontainer.database.*;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Repository;

import java.sql.*;
import java.util.*;

@Repository
public class MetadataRepository {
    private final Dialect dialect;
    private final Store ddl;

    public MetadataRepository(Dialect dialect, Store ddl) {
        this.dialect = dialect;
        this.ddl = ddl;
    }

    public void businessName(String name) {
        if (!ddl.names().businessTable(name)) throw Problem.denied();
    }

    public Map<String, Long> relations(List<String> tables) {
        if (tables.isEmpty()) return Map.of();
        tables.forEach(this::businessName);
        return dialect.relations(ddl.sql(), tables);
    }

    public List<String> names() {
        return Jdbc.connection(
                ddl.pool(),
                c -> {
                    var result = new ArrayList<String>();
                    try (var rows =
                            c.getMetaData()
                                    .getTables(
                                            dialect.catalog(c),
                                            dialect.mysql() ? null : pattern(c, dialect.schema()),
                                            "%",
                                            new String[] {"TABLE"})) {
                        while (rows.next())
                            if (dialect.schema()
                                            .equals(
                                                    rows.getString(
                                                            dialect.mysql()
                                                                    ? "TABLE_CAT"
                                                                    : "TABLE_SCHEM"))
                                    && ddl.names().businessTable(rows.getString("TABLE_NAME")))
                                result.add(rows.getString("TABLE_NAME"));
                    }
                    if (dialect instanceof Mysql mysql && mysql.wasManaged()) {
                        result.retainAll(mysql.innodbTables(c));
                    } else if (dialect instanceof Mysql mysql && mysql.managedIds()) {
                        var prepared = new ArrayList<String>();
                        for (String name : result)
                            if (dialect.relation(c, name) >= 0) prepared.add(name);
                        return prepared;
                    }
                    return result;
                });
    }

    private String pattern(Connection c, String name) throws SQLException {
        String esc = c.getMetaData().getSearchStringEscape();
        return name.replace(esc, esc + esc).replace("_", esc + "_").replace("%", esc + "%");
    }

    public TableInfo inspect(String name) {
        return Jdbc.connection(ddl.pool(), c -> inspect(c, name));
    }

    public TableInfo inspect(Connection c, String name) throws SQLException {
        if (ddl.names().systemTable(name)) throw Problem.denied();
        long relation = dialect.relation(c, name);
        if (relation < 0) throw Problem.conflict();
        String catalog = dialect.catalog(c), schema = dialect.mysql() ? null : dialect.schema();
        var md = c.getMetaData();
        var keys = new HashSet<String>();
        try (var r = md.getPrimaryKeys(catalog, schema, name)) {
            while (r.next()) keys.add(r.getString("COLUMN_NAME"));
        }
        var indexes = new LinkedHashMap<String, List<String>>();
        try (var r = md.getIndexInfo(catalog, schema, name, true, false)) {
            while (r.next()) {
                String col = r.getString("COLUMN_NAME");
                if (col != null && (dialect.mysql() || r.getString("FILTER_CONDITION") == null))
                    indexes.computeIfAbsent(r.getString("INDEX_NAME"), ignored -> new ArrayList<>())
                            .add(col);
            }
        }
        var cols = new ArrayList<TableInfo.Column>();
        try (var r =
                md.getColumns(
                        catalog,
                        schema == null ? null : pattern(c, schema),
                        dialect.mysql() ? name : pattern(c, name),
                        "%")) {
            while (r.next()) {
                if (!name.equals(r.getString("TABLE_NAME"))) continue;
                String col = r.getString("COLUMN_NAME"), nativeType = r.getString("TYPE_NAME");
                int code = r.getInt("DATA_TYPE"), size = r.getInt("COLUMN_SIZE");
                var type = Values.type(code, nativeType);
                boolean generated = "YES".equals(r.getString("IS_GENERATEDCOLUMN"));
                if (generated && dialect instanceof Mysql mysql)
                    generated = mysql.computed(c, name, col);
                boolean identity = "YES".equals(r.getString("IS_AUTOINCREMENT"));
                cols.add(
                        new TableInfo.Column(
                                col,
                                r.getInt("ORDINAL_POSITION"),
                                type,
                                code,
                                nativeType,
                                type == Values.TEXT ? size : 0,
                                size,
                                r.getInt("DECIMAL_DIGITS"),
                                r.getInt("NULLABLE") == DatabaseMetaData.columnNullable,
                                r.getString("COLUMN_DEF"),
                                keys.contains(col),
                                generated,
                                identity,
                                !keys.contains(col)
                                        && !generated
                                        && !identity
                                        && type != Values.OTHER,
                                r.getString("REMARKS")));
            }
        }
        cols.sort(Comparator.comparingInt(TableInfo.Column::position));
        return new TableInfo(
                dialect.schema(),
                name,
                relation,
                cols,
                List.copyOf(indexes.values()),
                dialect.constraints(c, name));
    }
}
