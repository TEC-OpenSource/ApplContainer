package dev.applcontainer.audit;

import dev.applcontainer.database.Stores.Store;

import org.springframework.stereotype.Service;

import tools.jackson.databind.ObjectMapper;

import java.util.*;

@Service
public class Audit {
    private final ObjectMapper json;

    private final Store meta;

    public Audit(ObjectMapper json, Store meta) {
        this.meta = meta;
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
    }

    /**
     * Store only the operation and target on failure, after the business transaction has rolled
     * back.
     */
    public <T> T attempt(
            long actor,
            Long table,
            String tableName,
            String operation,
            java.util.function.Supplier<T> work) {
        try {
            return work.get();
        } catch (RuntimeException failure) {
            try {
                var separate =
                        new org.springframework.transaction.support.TransactionTemplate(
                                meta.tx().getTransactionManager());
                separate.setPropagationBehavior(
                        org.springframework.transaction.TransactionDefinition
                                .PROPAGATION_REQUIRES_NEW);
                separate.executeWithoutResult(
                        tx ->
                                meta.statement(
                                                """
                                                INSERT INTO {logs}.audit_log(actor_id, table_id, target_name, operation, result,request_id,actor_role)
                                                VALUES (?, ?, ?, ?, 'FAILURE',?,?)
                                                """)
                                        .params(
                                                actor,
                                                table,
                                                tableName,
                                                operation,
                                                meta.names().uuid(EventContext.id()),
                                                EventContext.role())
                                        .update());
            } catch (org.springframework.dao.DataAccessException auditFailure) {
                failure.addSuppressed(auditFailure);
            }
            throw failure;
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
