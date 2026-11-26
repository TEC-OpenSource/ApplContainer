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
            long table,
            String key,
            String action,
            Map<String, ?> before,
            Map<String, ?> after) {
        store.sql()
                .sql(
                        "INSERT INTO"
                            + " app_meta.audit_log(actor_id,table_id,row_key,operation,before_value,after_value)"
                            + " VALUES (?,?,?,?,?,?)")
                .params(actor, table, key, action, safe(before), safe(after))
                .update();
    }

    /** Store only the operation and target on failure, after the business transaction has rolled back. */
    public <T> T attempt(long actor, Long table, String tableName, String operation,
                         java.util.function.Supplier<T> work) {
        try {
            return work.get();
        } catch (RuntimeException failure) {
            try {
                meta.sql().sql("""
                        INSERT INTO app_meta.audit_log(actor_id, table_id, target_name, operation, result)
                        VALUES (?, ?, ?, ?, 'FAILURE')
                        """).params(actor, table, tableName, operation).update();
            } catch (org.springframework.dao.DataAccessException auditFailure) {
                failure.addSuppressed(auditFailure);
            }
            throw failure;
        }
    }

    private static final java.util.regex.Pattern SENSITIVE = java.util.regex.Pattern.compile(
            "password|passwd|pwd|secret|token|credential|api.?key|인증|비밀번호",
            java.util.regex.Pattern.CASE_INSENSITIVE);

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
