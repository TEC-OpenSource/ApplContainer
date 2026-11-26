package dev.applcontainer.authorization;

import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.web.Problem;

import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class Access {
    public record Actor(long id, String name, boolean admin) {
        public void requireAdmin() {
            if (!admin) throw Problem.denied();
        }
    }

    public record Entry(long id, String name, long relation) {}

    private final Store meta;

    public Access(Store meta) {
        this.meta = meta;
    }

    public Actor actor() {
        String name = SecurityContextHolder.getContext().getAuthentication().getName();
        return meta.sql()
                .sql("SELECT id,username,role FROM app_meta.users WHERE username=?")
                .param(name)
                .query(
                        (r, i) ->
                                new Actor(
                                        r.getLong(1),
                                        r.getString(2),
                                        "ADMIN".equals(r.getString(3))))
                .optional()
                .orElseThrow(Problem::denied);
    }

    public List<Entry> entries(Actor a) {
        return meta.sql()
                .sql(
                        """
                        SELECT id,table_name,relation_id FROM app_meta.table_registry r WHERE
                        (? OR EXISTS (SELECT 1 FROM app_meta.table_permissions p WHERE p.table_id=r.id AND p.user_id=?))
                        ORDER BY table_name
                        """)
                .params(a.admin(), a.id())
                .query((r, i) -> new Entry(r.getLong(1), r.getString(2), r.getLong(3)))
                .list();
    }

    public Entry entry(Actor a, long id, boolean exclusive) {
        var entry =
                meta.sql()
                        .sql(
                                "SELECT id,table_name,relation_id FROM app_meta.table_registry"
                                    + " WHERE id=?"
                                        + (exclusive ? " FOR UPDATE" : " FOR SHARE"))
                        .param(id)
                        .query((r, i) -> new Entry(r.getLong(1), r.getString(2), r.getLong(3)))
                        .optional()
                        .orElseThrow(Problem::denied);
        if (!a.admin()
                && !meta.sql()
                        .sql(
                                "SELECT EXISTS(SELECT 1 FROM app_meta.table_permissions WHERE"
                                    + " table_id=? AND user_id=?)")
                        .params(id, a.id())
                        .query(Boolean.class)
                        .single()) throw Problem.denied();
        return entry;
    }

    public Set<String> keys(long table, Actor a) {
        if (a.admin()) return Set.of();
        return new HashSet<>(
                meta.sql()
                        .sql(
                                "SELECT row_key FROM app_meta.row_permissions WHERE table_id=? AND"
                                    + " user_id=?")
                        .params(table, a.id())
                        .query(String.class)
                        .list());
    }
}
