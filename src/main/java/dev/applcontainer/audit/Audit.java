package dev.applcontainer.audit;

import dev.applcontainer.database.Stores.Store;

import org.springframework.stereotype.Service;

import tools.jackson.databind.ObjectMapper;

import java.util.*;

@Service
public class Audit {
    private final ObjectMapper json;

    private final Store app;

    public Audit(ObjectMapper json, Store app) {
        this.app = app;
        this.json = json;
    }

    public void record(
            Store store,
            long actor,
            Long table,
            String key,
            String action,
            Map<String, ?> before,
            Map<String, ?> after) {
        group(store, actor, table, key, action, before, after, null);
    }

    public void group(
            Store store,
            long actor,
            Long table,
            String key,
            String action,
            Map<String, ?> before,
            Map<String, ?> after,
            UUID operationId) {
        try {
            store.statement(
                            "INSERT INTO"
                                + " {logs}.audit_log(actor_id,table_id,row_key,operation,before_value,after_value,request_id,actor_role,operation_id)"
                                + " VALUES (?,?,?,?,?,?,?,?,?)")
                    .params(
                            actor,
                            table,
                            key,
                            action,
                            safe(before),
                            safe(after),
                            store.names().uuid(actor == 0 && EventContext.id() == null ? operationId : EventContext.id()),
                            EventContext.role(),
                            store.names().uuid(operationId))
                    .update();
        } catch (RuntimeException failure) {
            EventContext.stage("AUDIT_INSERT");
            throw failure;
        }
    }

    public <T> T attempt(
            long actor,
            Long table,
            String tableName,
            String operation,
            java.util.function.Supplier<T> work) {
        EventContext.stage(operation);
        try {
            return work.get();
        } catch (RuntimeException failure) {
            failed(actor, table, tableName, operation, failure);
            throw failure;
        }
    }

    // The failed transaction cannot store its own failure. Never replace the original error
    // if the independent audit transaction also fails (for example, during an outage).
    public void failed(long actor, Long table, String tableName, String operation, RuntimeException failure) {
        var detail = EventContext.failure(failure, operation, table, tableName);
        try {
            var separate = new org.springframework.transaction.support.TransactionTemplate(
                    app.tx().getTransactionManager());
            separate.setPropagationBehavior(
                    org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            separate.executeWithoutResult(tx -> app.statement("""
                    INSERT INTO {logs}.audit_log(actor_id,table_id,target_name,operation,result,request_id,actor_role,after_value)
                    VALUES (?,?,?,?,'FAILURE',?,?,?)
                    """).params(actor, table, tableName, operation, app.names().uuid(EventContext.id()),
                            EventContext.role(), json.writeValueAsString(detail)).update());
        } catch (RuntimeException auditFailure) {
            failure.addSuppressed(auditFailure);
            EventContext.logFailure(auditFailure, FailureDetail.describe(auditFailure, "AUDIT_INSERT",
                    app.names().mysql() ? "MySQL" : "PostgreSQL", 0), operation, table, tableName, EventContext.id());
        }
    }

    private static final java.util.regex.Pattern SENSITIVE =
            java.util.regex.Pattern.compile(
                    "password|passwd|pwd|secret|token|credential|api.?key|private.?key|encryption.?key|암호화.?키|인증|비밀번호",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    public List<Map<String, Object>> columns(dev.applcontainer.metadata.TableInfo info) {
        return info.columns().stream()
                .map(
                        c ->
                                Map.<String, Object>of(
                                        "name",
                                        c.name(),
                                        "type",
                                        c.nativeType(),
                                        "precision",
                                        c.precision(),
                                        "scale",
                                        c.scale(),
                                        "nullable",
                                        c.nullable(),
                                        "hasDefault",
                                        c.defaultValue() != null,
                                        "primary",
                                        c.primary(),
                                        "generated",
                                        c.generated(),
                                        "identity",
                                        c.autoIncrement()))
                .toList();
    }

    public static boolean sensitive(String name) {
        return SENSITIVE.matcher(name).find();
    }

    public String rowKey(String column, String value) {
        return SENSITIVE.matcher(column).find() ? null : value;
    }

    private String safe(Map<String, ?> values) {
        if (values == null) return null;
        var copy = new LinkedHashMap<>(values);
        copy.keySet().removeIf(name -> SENSITIVE.matcher(name).find());
        return json.writeValueAsString(copy);
    }
}
