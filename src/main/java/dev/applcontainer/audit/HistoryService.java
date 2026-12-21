package dev.applcontainer.audit;

import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.web.Problem;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.*;
import java.time.Instant;
import java.util.*;

@Service
@Transactional("policyTransactions")
public class HistoryService {
    public record Event(String id, Instant occurredAt, String actorId, String username, String role,
            String tableId, String tableName, String rowKey, String operation, String result,
            String requestId, String operationId) {}

    public record Page(List<Event> events, String nextBeforeId) {}

    public record Detail(Event event, String beforeValue, String afterValue, boolean hasRelated, FailureDetail failure) {}

    // Legacy events without a request ID predate the current masking rules for primary keys.
    private static final String COLUMNS = """
            SELECT h.id,h.occurred_at,h.actor_id,u.username,h.actor_role,h.table_id,
                   COALESCE(h.target_name,t.table_name) AS table_name,
                   CASE WHEN h.request_id IS NOT NULL THEN h.row_key END AS row_key,h.operation,
                   CASE WHEN h.result='RECOVERY_NEEDED' THEN 'RECOVERY_REQUIRED' ELSE h.result END AS result,h.request_id,h.operation_id
            """;
    private static final String FROM = """
             FROM {logs}.audit_log h
             LEFT JOIN {users}.users u ON u.id=h.actor_id
             LEFT JOIN (
                SELECT id,table_name FROM {policies}.table_registry
                UNION ALL
                SELECT table_id,MAX(target_name) FROM {logs}.audit_log
                WHERE operation='DROP_TABLE' AND result IN ('SUCCESS','RECOVERED')
                GROUP BY table_id
             ) t ON t.id=h.table_id
            """;
    private final Store app;
    private final Access access;
    private final ObjectMapper json;

    public HistoryService(Store app, Access access, ObjectMapper json) {
        this.app = app;
        this.access = access;
        this.json = json;
    }

    public List<String> tableNames() {
        access.actor().requireAdmin();
        return app.statement("""
                SELECT DISTINCT COALESCE(h.target_name,t.table_name) AS name
                FROM {logs}.audit_log h LEFT JOIN {policies}.table_registry t ON t.id=h.table_id
                WHERE COALESCE(h.target_name,t.table_name) IS NOT NULL ORDER BY name
                """).query(String.class).list();
    }

    public Page list(Long beforeId, int limit, String operation, String result, String table, boolean partialTable,
            String requestId, Long tableId, UUID operationId) {
        access.actor().requireAdmin();
        if (limit < 1 || limit > 100 || beforeId != null && beforeId < 1
                || table.length() > 64 || operation.length() > 64
                || !Set.of("", "SUCCESS", "FAILURE", "PENDING", "RECOVERY_REQUIRED", "RECOVERED").contains(result)
                || (operationId == null) != (tableId == null) || tableId != null && tableId < 1)
            throw Problem.invalid("이력 조회 조건을 확인하세요.");
        var sql = new StringBuilder(COLUMNS).append(FROM).append(" WHERE 1=1");
        var params = new ArrayList<Object>();
        if (beforeId != null) {
            sql.append(" AND h.id < ?");
            params.add(beforeId);
        }
        if (!operation.isEmpty()) {
            sql.append(" AND h.operation=?");
            params.add(operation);
        }
        if (!result.isEmpty()) {
            sql.append(" AND h.result=?");
            params.add(result.equals("RECOVERY_REQUIRED") ? "RECOVERY_NEEDED" : result);
        }
        if (!table.isEmpty()) {
            sql.append(partialTable
                    ? " AND POSITION(LOWER(?) IN LOWER(COALESCE(h.target_name,t.table_name))) > 0"
                    : " AND COALESCE(h.target_name,t.table_name)=?");
            params.add(table);
        }
        if (!requestId.isEmpty()) {
            if (!requestId.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
                throw Problem.invalid("하이픈을 포함한 요청 ID 전체를 입력하세요.");
            sql.append(" AND h.request_id=?");
            params.add(app.names().uuid(UUID.fromString(requestId)));
        }
        if (operationId != null) {
            sql.append(" AND h.operation_id=? AND h.table_id=?");
            params.add(app.names().uuid(operationId));
            params.add(tableId);
        }
        sql.append(" ORDER BY h.id DESC LIMIT ?");
        params.add(limit + 1);
        var rows = app.statement(sql.toString()).params(params).query((r, i) -> event(r)).list();
        if (rows.size() <= limit) return new Page(rows, null);
        return new Page(rows.subList(0, limit), rows.get(limit - 1).id());
    }

    public Detail detail(long id) {
        access.actor().requireAdmin();
        return app.statement(COLUMNS + """
                ,h.before_value,h.after_value,
                EXISTS(SELECT 1 FROM {logs}.audit_log other WHERE other.table_id=h.table_id
                       AND other.operation_id=h.operation_id AND other.id<>h.id) AS has_related
                """ + FROM + " WHERE h.id=?")
                .param(id)
                .query((r, i) -> {
                    var event = event(r);
                    boolean failed = "FAILURE".equals(event.result());
                    String after = r.getString("after_value");
                    return new Detail(event, snapshot(r.getString("before_value")),
                            failed ? null : snapshot(after), r.getBoolean("has_related"),
                            failed ? failure(after) : null);
                })
                .optional()
                .orElseThrow(() -> new Problem(HttpStatus.NOT_FOUND, "해당 이력을 찾을 수 없습니다."));
    }

    private Event event(ResultSet r) throws SQLException {
        var time = r.getTimestamp("occurred_at", Calendar.getInstance(TimeZone.getTimeZone("UTC")));
        return new Event(r.getString("id"), time.toInstant(), r.getString("actor_id"),
                r.getString("username"), r.getString("actor_role"), r.getString("table_id"),
                r.getString("table_name"), r.getString("row_key"), r.getString("operation"),
                r.getString("result"), r.getString("request_id"), r.getString("operation_id"));
    }

    private FailureDetail failure(String stored) {
        if (stored == null) return null;
        try {
            return json.readValue(stored, FailureDetail.class);
        } catch (JacksonException ignored) {
            return null;
        }
    }

    private String snapshot(String stored) {
        if (stored == null) return null;
        try {
            var node = json.readTree(stored);
            if (node instanceof ObjectNode) {
                redact(node);
                return json.writerWithDefaultPrettyPrinter().writeValueAsString(node);
            }
        } catch (JacksonException ignored) {
            // Older or incomplete records may not contain a JSON object.
        }
        return "이전 형식의 기록이라 값을 표시할 수 없습니다.";
    }

    private void redact(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.without(object.propertyNames().stream().filter(Audit::sensitive).toList());
        }
        if (node.isContainer()) node.forEach(this::redact);
    }
}
