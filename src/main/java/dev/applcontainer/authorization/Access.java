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
        public void requireAdmin() {
            if (!admin) throw Problem.denied();
        }
    }

    public record Entry(long id, String name, long relation, long version, boolean publicRead) {}

    public record Mapping(String attribute, String column, boolean active) {}

    public record Policy(List<Mapping> mappings, Map<String, String> attributes, Set<String> assignedKeys) {
        public boolean permits(TableInfo table, Map<String, String> values) {
            if (!assignedKeys.isEmpty() && table.primary().size() == 1) {
                var pk = table.primary().getFirst();
                if (assignedKeys.contains(Records.keyPrefix(pk) + values.get(pk.name()))) return true;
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
            return column.jdbcType() == java.sql.Types.VARCHAR
                    && Set.of("varchar", "text").contains(column.nativeType());
        }
    }

    private final Store meta;

    public Access(Store meta) {
        this.meta = meta;
    }

    // One database-wide fence. Requests overlap, policy/schema writers wait for readers to finish.
    public void fence(boolean exclusive) {
        meta.statement(
                        exclusive
                                ? "SELECT pg_advisory_xact_lock(204126,2)"
                                : "SELECT pg_advisory_xact_lock_shared(204126,2)")
                .query((r, i) -> true)
                .single();
    }

    public Actor actor() {
        fence(false);
        String name = SecurityContextHolder.getContext().getAuthentication().getName();
        var actor =
                meta.statement(
                                "SELECT id,username,role,main_admin FROM {users}.users WHERE username=? AND"
                                        + " active")
                        .param(name)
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
            SELECT id,table_name,relation_id,metadata_version,public_read FROM {tables}.table_registry r
            WHERE (? OR public_read OR EXISTS (SELECT 1 FROM {tables}.table_permissions p
                WHERE p.table_id=r.id AND p.user_id=?))
            """;

    private List<Entry> visible(Actor actor, Long id) {
        var query =
                meta.statement(VISIBLE + (id == null ? " ORDER BY table_name" : " AND id=?"))
                        .params(actor.admin(), actor.id());
        if (id != null) query = query.param(id);
        return query.query(
                        (r, i) ->
                                new Entry(
                                        r.getLong(1),
                                        r.getString(2),
                                        r.getLong(3),
                                        r.getLong(4),
                                        r.getBoolean(5)))
                .list();
    }

    public List<Entry> entries(Actor actor) {
        return visible(actor, null);
    }

    public Entry entry(Actor actor, long id, boolean exclusive) {
        return visible(actor, id).stream().findFirst().orElseThrow(Problem::denied);
    }

    public List<Mapping> mappings(long id) {
        return meta.statement(
                        """
                        SELECT attribute_key,column_name,active FROM {tables}.attribute_mappings
                        WHERE table_id=? ORDER BY attribute_key,column_name
                        """)
                .param(id)
                .query((r, i) -> new Mapping(r.getString(1), r.getString(2), r.getBoolean(3)))
                .list();
    }

    public Map<String, String> attributes(long id) {
        var result = new LinkedHashMap<String, String>();
        meta.statement(
                        "SELECT attribute_key,attribute_value FROM {users}.user_attributes WHERE"
                                + " user_id=? ORDER BY attribute_key")
                .param(id)
                .query((r, i) -> result.put(r.getString(1), r.getString(2)))
                .list();
        return result;
    }

    public Policy policy(long table, Actor actor) {
        if (actor.admin()) return new Policy(List.of(), Map.of(), Set.of());
        var keys = meta.statement("SELECT key_type,key_value FROM {tables}.row_edit_grants WHERE table_id=? AND user_id=?")
                .params(table, actor.id())
                .query((r, i) -> r.getString(1) + r.getString(2))
                .list();
        return new Policy(mappings(table), attributes(actor.id()), Set.copyOf(keys));
    }
}
