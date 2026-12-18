package dev.applcontainer.schema;

import static dev.applcontainer.schema.TableDefinition.Action;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.data.Records;
import dev.applcontainer.database.*;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.*;
import dev.applcontainer.web.Problem;

import tools.jackson.databind.ObjectMapper;

import java.sql.*;
import java.util.*;

/**
 * Keep the original InnoDB table until both the swap and the registry/audit transaction succeed.
 */
final class MysqlSchemaChanges {
    private final Mysql db;
    private final MetadataRepository metadata;
    private final Store ddl;
    private final Audit audit;
    private final ObjectMapper json;

    MysqlSchemaChanges(
            Mysql db, MetadataRepository metadata, Store ddl, Audit audit, ObjectMapper json) {
        this.db = db;
        this.metadata = metadata;
        this.ddl = ddl;
        this.audit = audit;
        this.json = json;
    }

    SchemaService.Preview alter(
            Access.Actor actor,
            Access.Entry entry,
            List<Access.Mapping> mappings,
            TableDefinition.Change change,
            SchemaService.AlterRequest request,
            boolean apply) {
        String name = entry.name(), real = db.table(name);
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String work = "appl_work_" + suffix;
        String original = "appl_work_original_" + entry.id() + "_" + suffix;
        try (var c = ddl.pool().getConnection();
                var s = c.createStatement()) {
            var before = metadata.inspect(c, name);
            if (before.relation() != entry.relation()) throw Problem.conflict();
            checkDependencies(c, before);
            s.execute("CREATE TABLE " + db.table(work) + " LIKE " + real);
            boolean swapped = false;
            boolean committed = false;
            try {
                s.execute("ALTER TABLE " + db.table(work) + " " + clause(c, before, change));
                if (db.managedIds()) db.prepareWorkTable(c, work, name);
                var shape = metadata.inspect(c, work);
                var after =
                        new TableInfo(
                                db.schema(),
                                name,
                                before.relation(),
                                shape.columns(),
                                shape.uniqueKeys(),
                                shape.constraints());
                boolean keysChanged =
                        !before.primary().stream()
                                .map(Records::keyPrefix)
                                .toList()
                                .equals(after.primary().stream().map(Records::keyPrefix).toList());
                var invalid =
                        mappings.stream().filter(m -> change.invalidates(m.column())).toList();
                var grants =
                        ddl.statement(
                                        "SELECT user_id,key_type,key_value FROM"
                                            + " {policies}.row_edit_grants WHERE table_id=? ORDER BY"
                                            + " user_id,key_type,key_value")
                                .param(entry.id())
                                .query()
                                .listOfRows();
                if (apply && !db.managedIds() && shape.primary().size() == 1)
                    db.rowTriggers(c, work, name, shape.primary().getFirst());
                long next = nextIdentity(c, name);
                if (next > 0 && after.columns().stream().anyMatch(TableInfo.Column::autoIncrement))
                    s.execute("ALTER TABLE " + db.table(work) + " AUTO_INCREMENT=" + next);
                long count;
                boolean reset;
                SchemaService.Preview preview;
                s.execute("LOCK TABLES " + real + " WRITE," + db.table(work) + " WRITE");
                try {
                    if (db.relation(c, name) != before.relation()) throw Problem.conflict();
                    if (apply && nextIdentity(c, name) != next) throw Problem.conflict();
                    try (var r = s.executeQuery("SELECT COUNT(*) FROM " + real)) {
                        r.next();
                        count = r.getLong(1);
                    }
                    reset =
                            count > 0
                                    && (Boolean.TRUE.equals(request.reset())
                                            || change.action() == Action.DROP
                                            || change.action() == Action.TYPE);
                    long lost = reset || keysChanged ? grants.size() : 0;
                    String token =
                            Records.digest(
                                    json.writeValueAsBytes(
                                            List.of(
                                                    entry, before, change, count, reset, mappings,
                                                    grants)));
                    preview =
                            new SchemaService.Preview(
                                    name, count, before, after, reset, invalid, lost, token);
                    if (!apply) return preview;
                    if (!token.equals(request.token())) throw Problem.conflict();
                    if (reset && !name.equals(request.confirmation()))
                        throw Problem.invalid("초기화할 테이블 이름을 입력하세요.");
                    if (!reset && count > 0) copyRows(s, before, after, change, work, count);
                    // Both names change in one atomic DDL statement. The original retains its data
                    // and triggers.
                    s.execute(
                            "RENAME TABLE "
                                    + real
                                    + " TO "
                                    + db.table(original)
                                    + ","
                                    + db.table(work)
                                    + " TO "
                                    + real);
                    swapped = true;
                } finally {
                    s.execute("UNLOCK TABLES");
                }
                ddl.transaction(
                        tx -> {
                            if (reset || keysChanged)
                                ddl.statement(
                                                "DELETE FROM {policies}.row_edit_grants WHERE"
                                                        + " table_id=?")
                                        .param(entry.id())
                                        .update();
                            for (var m : invalid)
                                ddl.statement(
                                                "UPDATE {policies}.attribute_mappings SET"
                                                        + " active=false,updated_at=now(6) WHERE"
                                                        + " table_id=? AND attribute_key=? AND"
                                                        + " column_name=?")
                                        .params(entry.id(), m.attribute(), m.column())
                                        .update();
                            int n =
                                    ddl.statement(
                                                    "UPDATE {policies}.table_registry SET"
                                                        + " relation_id=?,metadata_version=metadata_version+1"
                                                        + " WHERE id=? AND relation_id=? AND"
                                                        + " metadata_version=?")
                                            .params(
                                                    shape.relation(),
                                                    entry.id(),
                                                    entry.relation(),
                                                    entry.version())
                                            .update();
                            if (n != 1) throw Problem.conflict();
                            if (reset)
                                audit.record(
                                        ddl,
                                        actor.id(),
                                        entry.id(),
                                        null,
                                        "TABLE_RESET",
                                        null,
                                        Map.of("count", count));
                            audit.record(
                                    ddl,
                                    actor.id(),
                                    entry.id(),
                                    null,
                                    "ALTER_TABLE",
                                    Map.of("columns", audit.columns(before)),
                                    Map.of(
                                            "columns",
                                            audit.columns(after),
                                            "disabledMappings",
                                            invalid,
                                            "removedRowGrants",
                                            preview.removedRowGrants()));
                            return null;
                        });
                committed = true;
                s.execute("DROP TABLE " + db.table(original));
                return preview;
            } finally {
                // A lost COMMIT response is ambiguous. Check the durable registry before restoring
                // names.
                if (swapped
                        && !committed
                        && ddl.statement(
                                        "SELECT EXISTS(SELECT 1 FROM {policies}.table_registry WHERE"
                                                + " id=? AND relation_id=? AND metadata_version=?)")
                                .params(entry.id(), entry.relation(), entry.version())
                                .query(Boolean.class)
                                .single()) {
                    s.execute(
                            "RENAME TABLE "
                                    + real
                                    + " TO "
                                    + db.table(work)
                                    + ","
                                    + db.table(original)
                                    + " TO "
                                    + real);
                }
                if (!committed) s.execute("DROP TABLE IF EXISTS " + db.table(work));
            }
        } catch (SQLException ex) {
            throw new org.springframework.jdbc.UncategorizedSQLException(
                    "MySQL table change", null, ex);
        }
    }

    private long nextIdentity(Connection c, String name) throws SQLException {
        try (var p =
                c.prepareStatement(
                        "SELECT auto_increment FROM information_schema.tables WHERE table_schema=?"
                                + " AND table_name=?")) {
            p.setString(1, db.schema());
            p.setString(2, name);
            try (var r = p.executeQuery()) {
                if (!r.next()) throw Problem.conflict();
                return r.getLong(1);
            }
        }
    }

    private void copyRows(
            Statement s,
            TableInfo before,
            TableInfo after,
            TableDefinition.Change change,
            String work,
            long count)
            throws SQLException {
        var from = new ArrayList<String>();
        var to = new ArrayList<String>();
        for (var col : before.columns()) {
            String name =
                    change.action() == Action.RENAME && col.name().equals(change.column())
                            ? change.target()
                            : col.name();
            if (!after.column(name).generated()) {
                from.add(db.quote(col.name()));
                to.add(db.quote(name));
            }
        }
        if (s.executeLargeUpdate(
                        "INSERT INTO "
                                + db.table(work)
                                + " ("
                                + String.join(",", to)
                                + ") SELECT "
                                + String.join(",", from)
                                + " FROM "
                                + db.table(before.name()))
                != count) throw Problem.conflict();
    }

    private void checkDependencies(Connection c, TableInfo before) throws SQLException {
        String name = before.name();
        db.checkRowReferences(c, name);
        if (db.managedIds()) {
            // The checked relation already proves the exact PK-tagged trigger pair (or read marker).
            // Refuse to swap a table with any additional triggers, regardless of their definer.
            try (var p = c.prepareStatement("SELECT COUNT(*) FROM information_schema.triggers"
                    + " WHERE event_object_schema=? AND BINARY event_object_table=BINARY ?")) {
                p.setString(1, db.schema());
                p.setString(2, name);
                try (var r = p.executeQuery()) {
                    if (!r.next() || r.getInt(1) != (before.primary().size() == 1 ? 2 : 1))
                        throw Problem.invalid("외부 트리거가 있는 테이블은 DBA가 구조를 변경해야 합니다.");
                }
            }
            return;
        }
        try (var p =
                c.prepareStatement(
                        """
                        SELECT EXISTS(SELECT 1 FROM information_schema.triggers WHERE event_object_schema=? AND event_object_table=?
                                  AND NOT (definer=CURRENT_USER() AND trigger_name REGEXP '^appl_(delete|update)_[a-f0-9]{32}$'))
                        """)) {
            p.setString(1, db.schema());
            p.setString(2, name);
            try (var r = p.executeQuery()) {
                r.next();
                if (r.getBoolean(1))
                    throw Problem.invalid("외래 키 또는 외부 트리거가 있는 테이블은 DBA가 구조를 변경해야 합니다.");
            }
        }
    }

    private String clause(Connection c, TableInfo before, TableDefinition.Change change)
            throws SQLException {
        String column = change.column() == null ? "" : db.quote(change.column());
        return switch (change.action()) {
            case TYPE, REQUIRED, NULLABLE -> {
                var col = before.column(change.column());
                try (var p =
                        c.prepareStatement(
                                """
                                SELECT column_type,extra,column_comment,collation_name FROM information_schema.columns
                                WHERE table_schema=? AND table_name=? AND column_name=?
                                """)) {
                    p.setString(1, db.schema());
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
                                        ? db.type(change.type())
                                        : nativeType)
                                + (collation != null && change.action() != Action.TYPE
                                        ? " COLLATE " + collation
                                        : "")
                                + (nullable ? " NULL" : " NOT NULL")
                                + (col.defaultValue() == null
                                        ? ""
                                        : " DEFAULT " + db.literal(col.defaultValue()))
                                + (col.autoIncrement() ? " AUTO_INCREMENT" : "")
                                + " COMMENT "
                                + db.literal(r.getString(3));
                    }
                }
            }
            case DEFAULT -> {
                var col = before.column(change.column());
                yield "ALTER COLUMN "
                        + column
                        + " SET DEFAULT "
                        + db.columnDefault(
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
                                                    : db.quote(change.target())))
                            + " ("
                            + String.join(",", change.columns().stream().map(db::quote).toList())
                            + ")";
            default -> change.clause(db, change.target(), false, false);
        };
    }

    private String dropKey(TableInfo before, String key) {
        if (!before.constraints().containsKey(key)
                && !("PRIMARY".equalsIgnoreCase(key)
                        && before.constraints().containsKey("PRIMARY")))
            throw Problem.invalid("키 이름을 확인하세요.");
        return "PRIMARY".equalsIgnoreCase(key) ? "DROP PRIMARY KEY" : "DROP INDEX " + db.quote(key);
    }
}
