package dev.applcontainer.authorization;

import dev.applcontainer.data.Records;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class Access {
    public record Actor(long id, String name, boolean admin, boolean mainAdmin) {
        public void requireMainAdmin() {
            if (!mainAdmin) throw Problem.denied();
        }

        public void requireAdmin() {
            if (!admin) throw Problem.denied();
        }
    }

    public enum EditMode { ATTRIBUTE, ROW }

    public record Entry(long id, String name, long relation, long version, boolean publicRead, EditMode editMode) {}

    public record Mapping(String attribute, String column, boolean active) {}

    public record Policy(EditMode mode, List<Mapping> mappings, Map<String, String> attributes, Set<String> assignedKeys) {
        public boolean permits(TableInfo table, Map<String, String> values) {
            if (mode == EditMode.ROW) {
                if (table.primary().size() != 1) return false;
                var pk = table.primary().getFirst();
                return assignedKeys.contains(Records.keyPrefix(pk) + values.get(pk.name()));
            }
            if (mappings.isEmpty()) return false;
            for (var mapping : mappings) {
                String expected = attributes.get(mapping.attribute());
                if (!mapping.active()
                        || expected == null
                        || expected.isBlank()
                        || !expected.equals(values.get(mapping.column()))) return false;
                if (table.columns().stream()
                        .noneMatch(col -> col.name().equals(mapping.column()) && compatible(col)))
                    return false;
            }
            return true;
        }

        public static boolean compatible(TableInfo.Column column) {
            return (column.jdbcType() == java.sql.Types.VARCHAR
                            || column.jdbcType() == java.sql.Types.LONGVARCHAR)
                    && Set.of("varchar", "text")
                            .contains(column.nativeType().toLowerCase(Locale.ROOT));
        }
    }

    private final Store app;

    public Access(Store app) {
        this.app = app;
    }

    // 조회는 동시에 허용하고 권한·구조 변경은 기존 요청의 트랜잭션이 끝날 때까지 대기
    public void fence(boolean exclusive) {
        app.statement(
                        app.names().mysql()
                                ? "SELECT id FROM {policies}.policy_lock WHERE id=1"
                                        + (exclusive ? " FOR UPDATE" : " FOR SHARE")
                                : exclusive
                                        ? "SELECT pg_advisory_xact_lock(204126,2)"
                                        : "SELECT pg_advisory_xact_lock_shared(204126,2)")
                .query((r, i) -> true)
                .optional().orElseThrow(dev.applcontainer.database.Stores.MissingInitialData::new);
    }

    public Actor actor() {
        fence(false);
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        // 퇴직이나 계정 차단 전 세션이 재사용되지 않도록 로그인 당시의 계정·EAI 설정 버전을 대조
        var employee = authentication.getPrincipal() instanceof dev.applcontainer.authentication.EaiAuthentication.Employee e ? e : null;
        var actor =
                app.statement(
                                "SELECT id,username,role,main_admin FROM {users}.users WHERE"
                                    + " username=? AND active AND (main_admin OR (im_managed AND im_employed AND im_generation=? AND EXISTS"
                                    + " (SELECT 1 FROM {users}.eai_settings WHERE id=1 AND enabled AND revision=?)))")
                        .params(authentication.getName(), employee == null ? -1L : employee.generation(),
                                employee == null ? -1L : employee.config().revision())
                        .query(
                                (r, i) ->
                                        new Actor(
                                                r.getLong(1),
                                                r.getString(2),
                                                "ADMIN".equals(r.getString(3)),
                                                r.getBoolean(4)))
                        .optional()
                        .orElseThrow(Problem::denied);
        dev.applcontainer.audit.EventContext.actor(actor);
        return actor;
    }

    private static final String VISIBLE =
            """
            SELECT id,table_name,relation_id,metadata_version,public_read,edit_mode FROM {policies}.table_registry r
            WHERE metadata_version>0 AND (? OR public_read OR EXISTS (SELECT 1 FROM {policies}.table_permissions p
                WHERE p.table_id=r.id AND p.user_id=?))
            """;

    public Set<String> pendingTables() {
        return new HashSet<>(app.statement(
                "SELECT table_name FROM {policies}.table_registry WHERE metadata_version<0")
                .query(String.class).list());
    }

    private List<Entry> visible(Actor actor, Long id) {
        var query =
                app.statement(VISIBLE + (id == null ? " ORDER BY table_name" : " AND id=?"))
                        .params(actor.admin(), actor.id());
        if (id != null) query = query.param(id);
        return query.query(
                        (r, i) ->
                                new Entry(
                                        r.getLong(1),
                                        r.getString(2),
                                        r.getLong(3),
                                        r.getLong(4),
                                        r.getBoolean(5),
                                        EditMode.valueOf(r.getString(6))))
                .list().stream().filter(entry -> app.names().businessTable(entry.name())).toList();
    }

    public List<Entry> entries(Actor actor) {
        return visible(actor, null);
    }

    public Entry entry(Actor actor, long id, boolean exclusive) {
        return visible(actor, id).stream().findFirst().orElseThrow(Problem::denied);
    }

    public List<Mapping> mappings(long id) {
        return app.statement(
                        """
                        SELECT attribute_key,column_name,active FROM {policies}.attribute_mappings
                        WHERE table_id=? ORDER BY attribute_key,column_name
                        """)
                .param(id)
                .query((r, i) -> new Mapping(r.getString(1), r.getString(2), r.getBoolean(3)))
                .list();
    }

    public Map<String, String> attributes(long id) {
        var result = new LinkedHashMap<String, String>();
        app.statement(
                        "SELECT attribute_key,attribute_value FROM {users}.user_attributes WHERE"
                                + " user_id=? ORDER BY attribute_key")
                .param(id)
                .query((r, i) -> result.put(r.getString(1), r.getString(2)))
                .list();
        return result;
    }

    public Policy policy(Entry table, Actor actor) {
        if (actor.admin()) return new Policy(table.editMode(), List.of(), Map.of(), Set.of());
        var mappings = mappings(table.id());
        if (table.editMode() == EditMode.ATTRIBUTE)
            return new Policy(table.editMode(), mappings, attributes(actor.id()), Set.of());
        var keys =
                app.statement(
                                "SELECT key_type,key_value FROM {policies}.row_edit_grants WHERE"
                                    + " table_id=? AND user_id=?")
                        .params(table.id(), actor.id())
                        .query((r, i) -> r.getString(1) + r.getString(2))
                        .list();
        return new Policy(table.editMode(), mappings, Map.of(), Set.copyOf(keys));
    }
}
