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

    private static final Set<String> SYSTEM =
            Set.of(
                    "table_registry",
                    "table_permissions",
                    "row_permissions",
                    "row_edit_grants",
                    "attribute_mappings",
                    "import_requests");

    private boolean business(String name) {
        if (name == null || SYSTEM.stream().anyMatch(key -> ddl.names().physical(key).equals(name))) return false;
        if (!dialect.mysql()) return true;
        String lower = name.toLowerCase(Locale.ROOT);
        return name.matches("[A-Za-z_][A-Za-z_0-9]*")
                && !lower.startsWith("appl_work_")
                && !lower.startsWith("appl_saved_");
    }

    public void businessName(String name) {
        if (!business(name)) throw Problem.denied();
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
                                    && business(rows.getString("TABLE_NAME")))
                                result.add(rows.getString("TABLE_NAME"));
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
                                        && type != Values.OTHER));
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
