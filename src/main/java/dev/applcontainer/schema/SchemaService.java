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

    private final MysqlSchemaChanges mysqlChanges;
    private final Store ddl;
    private final Store crud;
    private final Store reader;
    private final Access access;
    private final MetadataRepository metadata;
    private final Dialect dialect;
    private final Audit audit;
    private final ObjectMapper json;

    public SchemaService(
            MysqlSchemaChanges mysqlChanges,
            Store ddl,
            Store crud,
            Store reader,
            Access access,
            MetadataRepository metadata,
            Dialect dialect,
            Audit audit,
            ObjectMapper json) {
        this.mysqlChanges = mysqlChanges;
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
            var entries = ddl.statement("SELECT table_name,relation_id FROM {policies}.table_registry WHERE metadata_version>0")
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
            definition = new CreateParser(sql, dialect.mysql()).parse(dialect.schema());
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
        if (access.pendingTables().contains(name)) throw Problem.conflict();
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
                                else if (mysql.wasManaged()) mysql.prepareRegistration(c, name, crud, reader);
                                EventContext.stage("TABLE_IDENTITY");
                                return dialect.relation(c, name);
                            });
            if (mysql.wasManaged() && relation <= 0) throw Problem.conflict();
            if (mysql.managedIds() && relation < 0)
                throw Problem.invalid("DBA가 생성한 테이블의 기본 키와 트리거 설정을 확인하세요.");
            // MySQL CREATE is committed. On registration failure leave it unregistered for a retry.
            return ddl.transaction(c -> finishRegistration(c, actor, name, create != null, relation));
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
            if (!mysql.wasManaged() && !mysql.managedIds() && !mysql.objectsByDba()) {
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
            SchemaPlan.Shape before,
            SchemaPlan.Shape after,
            boolean requiresConfirmation,
            long discardedValues,
            List<Access.Mapping> invalidated,
            long removedRowGrants,
            String token) {}

    public Preview alter(long id, AlterRequest request, boolean apply) {
        requireSchemaChanges();
        EventContext.stage("SQL_VALIDATION");
        var change = new AlterParser(request.sql(), dialect.mysql()).change(dialect.schema());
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
        return audit.attempt(actor.id(), id, entry.name(), apply ? "ALTER_TABLE" : "ALTER_PREVIEW", () -> {
            if (Boolean.TRUE.equals(request.reset()))
                throw Problem.invalid("구조 변경 시 전체 행을 초기화할 수 없습니다.");
            var prepared = ddl.transaction(c -> {
                EventContext.stage("ALTER_VALIDATION");
                if (apply && !dialect.mysql()) {
                    try (var s = c.createStatement()) {
                        s.execute("LOCK TABLE " + dialect.rows(entry.name()) + " IN ACCESS EXCLUSIVE MODE");
                    }
                }
                var before = metadata.inspect(c, entry.name());
                if (before.relation() != entry.relation()) throw Problem.conflict();
                var plan = new SchemaPlan(dialect, c, before).project(change);
                var invalid = mappings.stream().filter(m -> change.invalidates(m.column())).toList();
                var grants = plan.clearGrants() ? ddl.statement("""
                        SELECT user_id,key_type,key_value FROM {policies}.row_edit_grants
                        WHERE table_id=? ORDER BY user_id,key_type,key_value
                        """).param(id).query().listOfRows() : List.of();
                String token = dev.applcontainer.data.Records.digest(json.writeValueAsBytes(
                        List.of(entry, change, plan.before(), plan.after(), plan.count(),
                                plan.discarded(), mappings, grants)));
                var preview = new Preview(entry.name(), plan.count(), plan.before(), plan.after(),
                        change.action() == TableDefinition.Action.DROP && plan.count() > 0,
                        plan.discarded(), invalid, grants.size(), token);
                var operation = new Operation(UUID.randomUUID(), id, entry.name(), entry.version(),
                        entry.relation(), plan.before(), plan.after(), invalid, plan.clearGrants(),
                        grants.size(), plan.count(), plan.discarded());
                String sql = "ALTER TABLE " + dialect.rows(entry.name()) + " " + plan.clause();
                if (apply) {
                    if (!token.equals(request.token())) throw Problem.conflict();
                    if (preview.requiresConfirmation() && !entry.name().equals(request.confirmation()))
                        throw Problem.invalid("컬럼을 삭제할 테이블 이름을 입력하세요.");
                    if (dialect.mysql()) {
                        mysqlChanges.begin(actor.id(), operation);
                    } else {
                        EventContext.stage("ALTER_TABLE");
                        try (var s = c.createStatement()) {
                            s.execute(sql);
                        }
                        var actual = metadata.inspect(c, entry.name());
                        operation.complete(ddl, actual.relation(), false);
                        audit.group(ddl, actor.id(), id, null, "ALTER_TABLE", Map.of("structure", plan.before()),
                                Map.of("structure", new SchemaPlan(dialect, c, actual).inspect(),
                                        "disabledMappings", invalid, "removedRowGrants", grants.size(),
                                        "discardedValues", plan.discarded()), operation.id());
                    }
                }
                return new Prepared(preview, operation, sql);
            });
            if (apply && dialect.mysql()) mysqlChanges.execute(actor.id(), prepared.operation(), prepared.sql());
            return prepared.preview();
        });
    }

    private record Prepared(Preview preview, Operation operation, String sql) {}

    // No SQL text, bound values or column defaults are persisted in the recovery record.
    record Operation(UUID id, long tableId, String table, long version, long relation, SchemaPlan.Shape before,
            SchemaPlan.Shape expected, List<Access.Mapping> invalid, boolean clearGrants, int removedRowGrants,
            long count, long discardedValues) {
        void complete(Store ddl, long actualRelation, boolean pending) {
            EventContext.stage("ALTER_PERMISSIONS");
            if (clearGrants)
                ddl.statement("DELETE FROM {policies}.row_edit_grants WHERE table_id=?")
                        .param(tableId).update();
            for (var m : invalid)
                ddl.statement("""
                        UPDATE {policies}.attribute_mappings SET active=false,updated_at=now()
                        WHERE table_id=? AND column_name=? AND attribute_key=?
                        """).params(tableId, m.column(), m.attribute()).update();
            EventContext.stage("ALTER_REGISTRY");
            int changed = pending ? ddl.statement("""
                    UPDATE {policies}.table_registry SET metadata_version=?,relation_id=?
                    WHERE id=? AND metadata_version=? AND relation_id=?
                    """).params(version + 1, actualRelation, tableId, -version, relation).update()
                    : ddl.statement("""
                    UPDATE {policies}.table_registry SET metadata_version=metadata_version+1
                    WHERE id=? AND metadata_version=? AND relation_id=?
                    """).params(tableId, version, relation).update();
            if (changed != 1) throw Problem.conflict();
        }
    }
}
