package dev.applcontainer.schema;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.audit.EventContext;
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
public class SchemaService implements org.springframework.beans.factory.SmartInitializingSingleton {
    @org.springframework.beans.factory.annotation.Value("${appl.db.existing:false}")
    private boolean existingDatabase;

    private final Store ddl;
    private final Store crud;
    private final Store reader;
    private final Access access;
    private final MetadataRepository metadata;
    private final Dialect dialect;
    private final Audit audit;
    private final ObjectMapper json;

    public SchemaService(
            Store ddl,
            Store crud,
            Store reader,
            Access access,
            MetadataRepository metadata,
            Dialect dialect,
            Audit audit,
            ObjectMapper json) {
        this.json = json;
        this.ddl = ddl;
        this.crud = crud;
        this.reader = reader;
        this.access = access;
        this.metadata = metadata;
        this.dialect = dialect;
        this.audit = audit;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (existingDatabase || !(dialect instanceof Mysql mysql)) return;
        access.fence(true);
        // Existing registrations predate the undo triggers. Only touch the registered physical table.
        ddl.transaction(c -> {
            var entries = ddl.statement("SELECT table_name,relation_id FROM {policies}.table_registry")
                    .query((r, i) -> Map.entry(r.getString(1), r.getLong(2))).list();
            for (var entry : entries) {
                String name = entry.getKey();
                if (!ddl.names().businessTable(name) || mysql.relation(c, name) != entry.getValue()) continue;
                var info = metadata.inspect(c, name);
                if (info.readOnlyReason().isEmpty())
                    mysql.rowTriggers(c, name, name, info.primary().getFirst());
            }
            return null;
        });
    }

    public long create(String sql) {
        requireSchemaChanges();
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        EventContext.stage("SQL_VALIDATION");
        TableDefinition definition;
        try {
            definition = new CreateParser(sql).parse(dialect.schema());
        } catch (Problem invalid) {
            audit.failed(actor.id(), null, null, "CREATE_TABLE", invalid);
            throw invalid;
        }
        EventContext.stage("CREATE_TABLE");
        return create(definition);
    }

    public long create(TableDefinition definition) {
        requireSchemaChanges();
        return apply(definition.name(), definition);
    }

    private void requireSchemaChanges() {
        if (dialect.objectsByDba())
            throw new Problem(org.springframework.http.HttpStatus.FORBIDDEN, "이 설치에서는 DBA가 테이블을 생성하고 구조를 변경합니다.");
    }

    public long register(String name) {
        return apply(name, null);
    }

    private long apply(String name, TableDefinition create) {
        access.fence(true);
        var actor = access.actor();
        metadata.businessName(name);
        actor.requireAdmin();
        String operation = create == null ? "REGISTER" : "CREATE_TABLE";
        return audit.attempt(
                actor.id(), null, name, operation, () -> applyDefinition(actor, name, create));
    }

    private long applyDefinition(Access.Actor actor, String name, TableDefinition create) {
        if (dialect instanceof Mysql mysql) {
            long relation =
                    ddl.transaction(
                            c -> {
                                if (create != null) mysql.createBusinessTable(c, create);
                                return dialect.relation(c, name);
                            });
            if (mysql.managedIds() && relation < 0)
                throw Problem.invalid("DBA가 생성한 테이블의 기본 키와 트리거 설정을 확인하세요.");
            try {
                return ddl.transaction(
                        c -> finishRegistration(c, actor, name, create != null, relation));
            } catch (RuntimeException failure) {
                // Do not touch DBA-owned grants or externally created tables.
                if (create == null) throw failure;
                try {
                    ddl.transaction(
                            c -> {
                                if (relation >= 0
                                        && dialect.relation(c, name) == relation
                                        && !ddl.statement(
                                                        "SELECT EXISTS(SELECT 1 FROM"
                                                            + " {policies}.table_registry WHERE"
                                                            + " table_name=? AND relation_id=?)")
                                                .params(name, relation)
                                                .query(Boolean.class)
                                                .single()) {
                                    try (var statement = c.createStatement()) {
                                        statement.execute("DROP TABLE " + dialect.table(name));
                                    }
                                }
                                return null;
                            });
                } catch (RuntimeException cleanup) {
                    EventContext.logFailure(cleanup, dev.applcontainer.audit.FailureDetail.describe(
                            cleanup, "REGISTRATION_CLEANUP", "MySQL", 0), "REGISTER", null, name, EventContext.id());
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }
        return ddl.transaction(
                c -> {
                    if (create != null)
                        try (var s = c.createStatement()) {
                            s.execute(dialect.create(create));
                        }
                    return finishRegistration(c, actor, name, create != null, null);
                });
    }

    private long finishRegistration(
            Connection c, Access.Actor actor, String name, boolean created, Long expected)
            throws SQLException {
        EventContext.stage("TABLE_ACCESS");
        dialect.verifyAccess(c, name, crud, reader);
        EventContext.stage("REGISTRATION_LOCK");
        dialect.lockRegistration(c, name);
        EventContext.stage("METADATA");
        var info = metadata.inspect(c, name);
        if (expected != null && info.relation() != expected) throw Problem.conflict();
        if (dialect instanceof Mysql mysql && info.primary().size() == 1) {
            EventContext.stage("REFERENCE_CHECK");
            mysql.checkRowReferences(c, name);
            if (!mysql.managedIds() && !mysql.objectsByDba()) {
                EventContext.stage("ROW_TRIGGERS");
                mysql.rowTriggers(c, name, name, info.primary().getFirst());
            }
        }
        EventContext.stage("REGISTRY_INSERT");
        long id = dialect.register(c, name, info.relation());
        EventContext.stage("AUDIT_INSERT");
        if (created)
            audit.record(ddl, actor.id(), id, null, "CREATE_TABLE", null, Map.of("table", name));
        audit.record(ddl, actor.id(), id, null, "REGISTER", null, Map.of("table", name));
        EventContext.stage("REGISTRATION_COMMIT");
        return id;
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
        requireSchemaChanges();
        EventContext.stage("SQL_VALIDATION");
        var change = new AlterParser(request.sql()).change(dialect.schema());
        EventContext.stage("ALTER_ACCESS");
        return alter(id, change, request, apply);
    }

    public Preview alter(
            long id, TableDefinition.Change change, AlterRequest request, boolean apply) {
        requireSchemaChanges();
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, false);
        if (!entry.name().equals(change.table())) throw Problem.invalid("선택한 테이블 이름을 확인하세요.");
        var mappings = access.mappings(id);
        if (dialect instanceof Mysql mysql)
            return audit.attempt(
                    actor.id(),
                    id,
                    entry.name(),
                    apply ? "ALTER_TABLE" : "ALTER_PREVIEW",
                    () ->
                            new MysqlSchemaChanges(mysql, metadata, ddl, audit, json)
                                    .alter(actor, entry, mappings, change, request, apply));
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
                                        boolean clearGrants =
                                                reset
                                                        || !before.primary().stream()
                                                                .map(
                                                                        dev.applcontainer.data
                                                                                        .Records
                                                                                ::keyPrefix)
                                                                .toList()
                                                                .equals(
                                                                        after.primary().stream()
                                                                                .map(
                                                                                        dev
                                                                                                        .applcontainer
                                                                                                        .data
                                                                                                        .Records
                                                                                                ::keyPrefix)
                                                                                .toList());
                                        var lostGrants =
                                                clearGrants
                                                        ? ddl.statement(
                                                                        "SELECT"
                                                                            + " user_id,key_type,key_value"
                                                                            + " FROM"
                                                                            + " {policies}.row_edit_grants"
                                                                            + " WHERE table_id=?"
                                                                            + " ORDER BY"
                                                                            + " user_id,key_type,key_value")
                                                                .param(id)
                                                                .query()
                                                                .listOfRows()
                                                        : List.of();
                                        var fingerprint =
                                                List.of(
                                                        entry,
                                                        before,
                                                        change,
                                                        count,
                                                        reset,
                                                        mappings,
                                                        lostGrants);
                                        String token =
                                                dev.applcontainer.data.Records.digest(
                                                        json.writeValueAsBytes(fingerprint));
                                        var preview =
                                                new Preview(
                                                        name,
                                                        count,
                                                        before,
                                                        after,
                                                        reset,
                                                        invalid,
                                                        lostGrants.size(),
                                                        token);
                                        if (!apply) return preview;
                                        if (!token.equals(request.token()))
                                            throw Problem.conflict();
                                        if (reset && !name.equals(request.confirmation()))
                                            throw Problem.invalid("초기화할 테이블 이름을 입력하세요.");
                                        if (reset) {
                                            var op = UUID.randomUUID();
                                            s.execute("TRUNCATE TABLE " + real + " RESTRICT");
                                            audit.group(
                                                    ddl,
                                                    actor.id(),
                                                    id,
                                                    null,
                                                    "TABLE_RESET",
                                                    null,
                                                    Map.of("count", count),
                                                    op);
                                        }
                                        s.execute(
                                                "ALTER TABLE "
                                                        + real
                                                        + " "
                                                        + change.clause(
                                                                dialect, key, reset, false));
                                        if (clearGrants)
                                            ddl.statement(
                                                            "DELETE FROM {policies}.row_edit_grants"
                                                                + " WHERE table_id=?")
                                                    .param(id)
                                                    .update();
                                        for (var m : invalid)
                                            ddl.statement(
                                                            """
                                                            UPDATE {policies}.attribute_mappings SET active=false,updated_at=now()
                                                            WHERE table_id=? AND column_name=? AND attribute_key=?
                                                            """)
                                                    .params(id, m.column(), m.attribute())
                                                    .update();
                                        ddl.statement(
                                                        "UPDATE {policies}.table_registry SET"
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
                                                        "removedRowGrants",
                                                        lostGrants.size(),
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
