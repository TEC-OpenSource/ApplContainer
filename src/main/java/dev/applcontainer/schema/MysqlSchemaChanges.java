package dev.applcontainer.schema;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.audit.EventContext;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.*;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.MetadataRepository;
import dev.applcontainer.schema.SchemaService.Operation;
import dev.applcontainer.web.Problem;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.ObjectMapper;

import java.sql.*;
import java.util.*;

/** The policy fence is held on APP, independently of MySQL's implicit commit on DDL. */
@Service
public class MysqlSchemaChanges {
    private final Store app;
    private final Store ddl;
    private final Dialect db;
    private final Access access;
    private final MetadataRepository metadata;
    private final ObjectMapper json;
    private final Audit audit;

    public MysqlSchemaChanges(Store app, Store ddl, Dialect db, Access access,
            MetadataRepository metadata, ObjectMapper json, Audit audit) {
        this.app = app;
        this.ddl = ddl;
        this.db = db;
        this.access = access;
        this.metadata = metadata;
        this.json = json;
        this.audit = audit;
    }

    // A negative version is never exposed to a client. PENDING and this flag commit together.
    void begin(long actor, Operation op) {
        EventContext.stage(op.expected() == null ? "DROP_PENDING" : "ALTER_PENDING");
        if (ddl.statement("""
                UPDATE {policies}.table_registry SET metadata_version=?
                WHERE id=? AND relation_id=? AND metadata_version=?
                """).params(-op.version(), op.tableId(), op.relation(), op.version()).update() != 1)
            throw Problem.conflict();
        record(actor, op, "PENDING", op);
    }

    private void record(long actor, Operation op, String result, Object detail) {
        EventContext.stage("AUDIT_INSERT");
        // result is varchar(16) on existing installations.
        ddl.statement("""
                INSERT INTO {logs}.audit_log(actor_id,table_id,target_name,operation,result,
                    request_id,actor_role,operation_id,before_value,after_value)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """).params(actor, op.tableId(), op.table(), op.action(), result, Objects.toString(EventContext.id(), op.id().toString()),
                        actor == 0 ? "SYSTEM" : Objects.toString(EventContext.role(), "ADMIN"), op.id().toString(),
                        json.writeValueAsString(op.before()), json.writeValueAsString(detail)).update();
    }

    void execute(long actor, Operation op, String sql) {
        try {
            EventContext.stage(op.action());
            Jdbc.connection(ddl.pool(), c -> {
                try (var s = c.createStatement()) {
                    s.execute(sql);
                }
                return null;
            });
        } catch (RuntimeException failure) {
            try {
                reconcile(actor, op, true);
            } catch (RuntimeException unresolved) {
                failure.addSuppressed(unresolved);
                markUnresolved(actor, op, failure);
            }
            EventContext.stage(op.action());
            throw failure;
        }
        try {
            reconcile(actor, op, false);
        } catch (RuntimeException failure) {
            markUnresolved(actor, op, failure);
            throw failure;
        }
    }

    private void markUnresolved(long actor, Operation op, RuntimeException failure) {
        String stage = EventContext.stage();
        try {
            ddl.transaction(c -> {
                record(actor, op, "RECOVERY_NEEDED", Map.of("stage", Objects.toString(stage, op.action()),
                        "expected", op.expected() == null ? "DROP_TABLE" : op.expected()));
                return null;
            });
        } catch (RuntimeException unavailable) {
            failure.addSuppressed(unavailable);
        } finally {
            EventContext.stage(stage);
        }
    }

    private void reconcile(long actor, Operation op, boolean recovering) {
        ddl.transaction(c -> {
            boolean drop = op.expected() == null;
            EventContext.stage(drop ? "DROP_RECONCILE" : "ALTER_RECONCILE");
            if (drop) {
                // Only reconcile the observed state. Never replay a destructive statement.
                if (((Mysql) db).missingTable(c, op.table())) {
                    op.removeRegistration(ddl, true);
                    record(actor, op, recovering ? "RECOVERED" : "SUCCESS", op.dropResult());
                    return null;
                }
            } else db.lockRegistration(c, op.table());
            var table = metadata.inspect(c, op.table());
            var actual = new SchemaPlan(db, c, table).inspect();
            try (var s = c.createStatement();
                    var r = s.executeQuery("SELECT COUNT(*) FROM " + db.table(op.table()))) {
                if (!r.next() || r.getLong(1) != op.count()) throw Problem.conflict();
            }
            if (!drop && op.expected().equals(actual)) {
                op.complete(ddl, table.relation(), true);
                record(actor, op, recovering ? "RECOVERED" : "SUCCESS", Map.of("structure", actual,
                        "disabledMappings", op.invalid(), "removedRowGrants", op.removedRowGrants(),
                        "discardedValues", op.discardedValues()));
            } else if (recovering && op.before().equals(actual) && op.relation() == table.relation()) {
                if (ddl.statement("""
                        UPDATE {policies}.table_registry SET metadata_version=?
                        WHERE id=? AND metadata_version=? AND relation_id=?
                        """).params(op.version(), op.tableId(), -op.version(), op.relation()).update() != 1)
                    throw Problem.conflict();
                record(actor, op, "FAILURE", Map.of("structure", actual, "applied", false));
            } else {
                throw new Problem(org.springframework.http.HttpStatus.CONFLICT,
                        "실제 구조 또는 행 수가 예상과 다릅니다. History Management에서 확인하세요.");
            }
            return null;
        });
    }

    private List<Operation> pending() {
        if (!db.mysql()) return List.of();
        return app.statement("""
                SELECT h.after_value,t.id,t.table_name,t.relation_id,t.metadata_version,h.operation_id,h.operation
                FROM {policies}.table_registry t JOIN {logs}.audit_log h ON h.table_id=t.id
                WHERE t.metadata_version<0 AND h.id=(
                    SELECT MAX(a.id) FROM {logs}.audit_log a WHERE a.table_id=t.id
                    AND a.operation IN ('ALTER_TABLE','DROP_TABLE') AND a.result='PENDING')
                """).query((r, i) -> {
                    var op = json.readValue(r.getString(1), Operation.class);
                    if (op.tableId() != r.getLong(2) || !op.table().equals(r.getString(3))
                            || op.relation() != r.getLong(4) || op.version() != -r.getLong(5)
                            || !op.id().toString().equals(r.getString(6)) || !op.action().equals(r.getString(7))
                            || !ddl.names().businessTable(op.table()))
                        throw Problem.conflict();
                    return op;
                }).list();
    }

    public record Recovery(UUID id, String table, long count, SchemaPlan.Shape before,
            SchemaPlan.Shape expected, SchemaPlan.Shape actual, String operation) {}

    @Transactional("policyTransactions")
    public List<Recovery> outstanding() {
        access.actor().requireAdmin();
        return pending().stream().map(op -> {
            SchemaPlan.Shape actual = null;
            try {
                actual = ddl.transaction(c -> op.expected() == null && ((Mysql) db).missingTable(c, op.table())
                        ? null : new SchemaPlan(db, c, metadata.inspect(c, op.table())).inspect());
            } catch (RuntimeException unavailable) {
                EventContext.logFailure(unavailable, dev.applcontainer.audit.FailureDetail.describe(
                        unavailable, op.expected() == null ? "DROP_RECONCILE" : "ALTER_RECONCILE", "MySQL", 0),
                        op.action(), op.tableId(), op.table(), EventContext.id());
            }
            return new Recovery(op.id(), op.table(), op.count(), op.before(), op.expected(), actual, op.action());
        }).toList();
    }

    @Transactional("policyTransactions")
    public void recover(UUID id) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var op = pending().stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow(Problem::conflict);
        audit.attempt(actor.id(), op.tableId(), op.table(), op.expected() == null ? "DROP_RECOVERY" : "ALTER_RECOVERY", () -> {
            reconcile(actor.id(), op, true);
            return null;
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional("policyTransactions")
    public void resume() {
        if (!db.mysql() || !app.statement("SELECT EXISTS(SELECT 1 FROM {policies}.table_registry WHERE metadata_version<0)")
                .query(Boolean.class).single()) return;
        access.fence(true);
        for (var op : pending()) {
            try {
                reconcile(0, op, true);
            } catch (RuntimeException failure) {
                markUnresolved(0, op, failure);
                audit.failed(0, op.tableId(), op.table(), op.expected() == null ? "DROP_RECOVERY" : "ALTER_RECOVERY", failure);
            }
        }
    }
}
