package dev.applcontainer.schema;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.*;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.*;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Service;

import tools.jackson.databind.ObjectMapper;

import java.sql.*;
import java.util.*;

@Service
@org.springframework.transaction.annotation.Transactional("policyTransactions")
public class SchemaService {
    private final Store ddl;
    private final Access access;
    private final MetadataRepository metadata;
    private final Dialect dialect;
    private final Audit audit;
    private final ObjectMapper json;

    public SchemaService(
            Store ddl,
            Access access,
            MetadataRepository metadata,
            Dialect dialect,
            Audit audit,
            ObjectMapper json) {
        this.json = json;
        this.ddl = ddl;
        this.access = access;
        this.metadata = metadata;
        this.dialect = dialect;
        this.audit = audit;
    }

    public long create(String sql) {
        access.fence(true);
        access.actor().requireAdmin();
        return create(new CreateParser(sql).parse(dialect.schema()));
    }

    public long create(TableDefinition definition) {
        return apply(definition.name(), dialect.create(definition));
    }

    public long register(String name) {
        return apply(name, null);
    }

    private long apply(String name, String create) {
        access.fence(true);
        var actor = access.actor();
        metadata.businessName(name);
        actor.requireAdmin();
        String operation = create == null ? "REGISTER" : "CREATE_TABLE";
        return audit.attempt(
                actor.id(),
                null,
                name,
                operation,
                () ->
                        ddl.transaction(
                                c -> {
                                    if (create != null) {
                                        try (var statement = c.createStatement()) {
                                            statement.execute(create);
                                        }
                                    } else {
                                        dialect.lockRegistration(c, name);
                                    }
                                    var info = metadata.inspect(c, name);
                                    dialect.grant(c, name);
                                    long id = dialect.register(c, info.name(), info.relation());
                                    if (create != null)
                                        audit.record(
                                                ddl,
                                                actor.id(),
                                                id,
                                                null,
                                                "CREATE_TABLE",
                                                null,
                                                Map.of("table", name));
                                    audit.record(
                                            ddl,
                                            actor.id(),
                                            id,
                                            null,
                                            "REGISTER",
                                            null,
                                            Map.of("table", name));
                                    return id;
                                }));
    }

    public record AlterRequest(String sql, Boolean reset, String confirmation, String token) {}

    public record Preview(
            String table,
            long count,
            TableInfo before,
            TableInfo after,
            boolean resets,
            List<Access.Mapping> invalidated,
            long removedRowGrants,
            String token) {}

    public Preview alter(long id, AlterRequest request, boolean apply) {
        return alter(id, new AlterParser(request.sql()).change(dialect.schema()), request, apply);
    }

    public Preview alter(
            long id, TableDefinition.Change change, AlterRequest request, boolean apply) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, false);
        if (!entry.name().equals(change.table())) throw Problem.invalid("선택한 테이블 이름을 확인하세요.");
        var mappings = access.mappings(id);
        return audit.attempt(
                actor.id(),
                id,
                entry.name(),
                apply ? "ALTER_TABLE" : "ALTER_PREVIEW",
                () ->
                        ddl.transaction(
                                c -> {
                                    String name = entry.name(), real = dialect.rows(name);
                                    String clone =
                                            "preview_"
                                                    + UUID.randomUUID().toString().replace("-", "");
                                    try (var s = c.createStatement()) {
                                        s.execute(
                                                "LOCK TABLE "
                                                        + real
                                                        + " IN "
                                                        + (apply ? "ACCESS EXCLUSIVE" : "SHARE")
                                                        + " MODE");
                                        var before = metadata.inspect(c, name);
                                        if (before.relation() != entry.relation())
                                            throw Problem.conflict();
                                        long count;
                                        try (var rows =
                                                s.executeQuery("SELECT count(*) FROM " + real)) {
                                            rows.next();
                                            count = rows.getLong(1);
                                        }
                                        boolean reset =
                                                count > 0
                                                        && (Boolean.TRUE.equals(request.reset())
                                                                || change.action()
                                                                        == TableDefinition.Action
                                                                                .DROP
                                                                || change.action()
                                                                        == TableDefinition.Action
                                                                                .TYPE);
                                        String key =
                                                change.replacedConstraint() == null
                                                        ? change.target()
                                                        : change.replacedConstraint();
                                        var point = c.setSavepoint();
                                        s.execute(
                                                "CREATE TABLE "
                                                        + dialect.table(clone)
                                                        + " (LIKE "
                                                        + dialect.table(name)
                                                        + " INCLUDING ALL)");
                                        String previewKey = key;
                                        if (change.action() == TableDefinition.Action.DROP_KEY
                                                || change.replacedConstraint() != null) {
                                            previewKey = matchingKey(c, name, key, clone);
                                        }
                                        s.execute(
                                                "ALTER TABLE ONLY "
                                                        + dialect.table(clone)
                                                        + " "
                                                        + change.clause(
                                                                dialect, previewKey, reset, true));
                                        var copied = metadata.inspect(c, clone);
                                        var after =
                                                new TableInfo(
                                                        before.schema(),
                                                        name,
                                                        before.relation(),
                                                        copied.columns(),
                                                        copied.uniqueKeys());
                                        c.rollback(point);
                                        c.releaseSavepoint(point);
                                        var invalid =
                                                mappings.stream()
                                                        .filter(m -> change.invalidates(m.column()))
                                                        .toList();
                                        boolean clearGrants = reset || !before.primary().stream()
                                                .map(dev.applcontainer.data.Records::keyPrefix).toList().equals(
                                                        after.primary().stream().map(dev.applcontainer.data.Records::keyPrefix).toList());
                                        var lostGrants = clearGrants ? ddl.statement(
                                                "SELECT user_id,key_type,key_value FROM {tables}.row_edit_grants WHERE table_id=? ORDER BY user_id,key_type,key_value")
                                                .param(id).query().listOfRows() : List.of();
                                        var fingerprint =
                                                List.of(
                                                        entry, before, change, count, reset,
                                                        mappings, lostGrants);
                                        String token =
                                                dev.applcontainer.data.Records.digest(
                                                        json.writeValueAsBytes(fingerprint));
                                        var preview =
                                                new Preview(
                                                        name, count, before, after, reset, invalid, lostGrants.size(),
                                                        token);
                                        if (!apply) return preview;
                                        if (!token.equals(request.token()))
                                            throw Problem.conflict();
                                        if (reset && !name.equals(request.confirmation()))
                                            throw Problem.invalid("초기화할 테이블 이름을 입력하세요.");
                                        if (reset) {
                                            var op = UUID.randomUUID();
                                            ddl.statement(
                                                            "INSERT INTO"
                                                                + " {logs}.table_backups(operation_id,table_id,table_name,metadata,row_count)"
                                                                + " VALUES (?,?,?,?,?)")
                                                    .params(
                                                            op,
                                                            id,
                                                            name,
                                                            json.writeValueAsString(before),
                                                            count)
                                                    .update();
                                            try (var p =
                                                    c.prepareStatement(
                                                            ddl.names()
                                                                            .sql(
                                                                                    "INSERT INTO"
                                                                                        + " {logs}.table_backup_rows")
                                                                    + " SELECT ?,to_jsonb(t) FROM "
                                                                    + real
                                                                    + " AS t")) {
                                                p.setObject(1, op);
                                                if (p.executeLargeUpdate() != count)
                                                    throw Problem.conflict();
                                            }
                                            s.execute("TRUNCATE TABLE " + real + " RESTRICT");
                                            audit.group(
                                                    ddl,
                                                    actor.id(),
                                                    id,
                                                    null,
                                                    "TABLE_RESET",
                                                    null,
                                                    Map.of("backup", op, "count", count),
                                                    op);
                                        }
                                        s.execute(
                                                "ALTER TABLE "
                                                        + real
                                                        + " "
                                                        + change.clause(
                                                                dialect, key, reset, false));
                                        if (clearGrants)
                                            ddl.statement("DELETE FROM {tables}.row_edit_grants WHERE table_id=?").param(id).update();
                                        for (var m : invalid)
                                            ddl.statement(
                                                            """
                                                            UPDATE {tables}.attribute_mappings SET active=false,updated_at=now()
                                                            WHERE table_id=? AND column_name=? AND attribute_key=?
                                                            """)
                                                    .params(id, m.column(), m.attribute())
                                                    .update();
                                        ddl.statement(
                                                        "UPDATE {tables}.table_registry SET"
                                                            + " metadata_version=metadata_version+1"
                                                            + " WHERE id=?")
                                                .param(id)
                                                .update();
                                        var actual = metadata.inspect(c, name);
                                        audit.record(
                                                ddl,
                                                actor.id(),
                                                id,
                                                null,
                                                "ALTER_TABLE",
                                                Map.of(
                                                        "columns",
                                                        audit.columns(before),
                                                        "keys",
                                                        before.uniqueKeys()),
                                                Map.of(
                                                        "columns",
                                                        audit.columns(actual),
                                                        "keys",
                                                        actual.uniqueKeys(),
                                                        "removedRowGrants", lostGrants.size(),
                                                        "disabledMappings",
                                                        invalid));
                                        return preview;
                                    }
                                }));
    }

    private String matchingKey(Connection c, String table, String name, String clone)
            throws SQLException {
        try (var p =
                c.prepareStatement(
                        """
                        SELECT b.conname FROM pg_catalog.pg_constraint a JOIN pg_catalog.pg_constraint b
                        ON a.contype=b.contype AND pg_get_constraintdef(a.oid)=pg_get_constraintdef(b.oid)
                        WHERE a.conrelid=?::regclass AND a.conname=? AND a.contype IN ('p','u')
                        AND b.conrelid=?::regclass
                        """)) {
            p.setString(1, dialect.table(table));
            p.setString(2, name);
            p.setString(3, dialect.table(clone));
            try (var r = p.executeQuery()) {
                if (!r.next()) throw Problem.invalid("Primary Key 또는 Unique 제약 이름을 확인하세요.");
                return r.getString(1);
            }
        }
    }
}
