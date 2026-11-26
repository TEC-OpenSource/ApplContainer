package dev.applcontainer.authorization;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.data.*;
import dev.applcontainer.database.Jdbc;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.*;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class PermissionService {
    public record Grant(long userId, String key, boolean enabled) {}

    public record UserItem(long id, String name) {}

    public record Assignment(long userId, String key) {}

    public record Permissions(
            List<UserItem> users, List<Long> tableUsers, List<Assignment> assignments) {}

    private final Store meta, crud;
    private final Access access;
    private final MetadataRepository metadata;
    private final DataRepository data;
    private final Audit audit;

    public PermissionService(
            Store meta,
            Store crud,
            Access access,
            MetadataRepository metadata,
            DataRepository data,
            Audit audit) {
        this.meta = meta;
        this.crud = crud;
        this.access = access;
        this.metadata = metadata;
        this.data = data;
        this.audit = audit;
    }

    public Permissions permissions(long id) {
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, false);
        var t = metadata.inspect(entry.name());
        if (entry.relation() != t.relation()) throw Problem.conflict();
        var users =
                meta.sql()
                        .sql(
                                "SELECT id,username FROM app_meta.users WHERE role='USER' ORDER BY"
                                    + " username")
                        .query((r, i) -> new UserItem(r.getLong(1), r.getString(2)))
                        .list();
        var allowed =
                meta.sql()
                        .sql("SELECT user_id FROM app_meta.table_permissions WHERE table_id=?")
                        .param(id)
                        .query(Long.class)
                        .list();
        if (!t.readOnlyReason().isEmpty()) return new Permissions(users, allowed, List.of());
        String prefix = Records.keyPrefix(t.primary().getFirst());
        var rows =
                meta
                        .sql()
                        .sql(
                                "SELECT user_id,row_key FROM app_meta.row_permissions WHERE"
                                    + " table_id=?")
                        .param(id)
                        .query((r, i) -> new Assignment(r.getLong(1), r.getString(2)))
                        .list()
                        .stream()
                        .filter(g -> g.key().startsWith(prefix))
                        .map(g -> new Assignment(g.userId(), g.key().substring(prefix.length())))
                        .toList();
        return new Permissions(users, allowed, rows);
    }

    public void change(long id, Grant g) {
        var actor = access.actor();
        actor.requireAdmin();
        String operation = g.enabled() ? "GRANT" : "REVOKE";
        audit.attempt(actor.id(), id, null, operation, () -> {
            update(id, g, actor, operation);
            return null;
        });
    }

    private void update(long id, Grant g, Access.Actor actor, String operation) {
        meta.tx()
                .executeWithoutResult(
                        tx -> {
                            var entry = access.entry(actor, id, true);
                            var t = metadata.inspect(entry.name());
                            if (t.relation() != entry.relation()) throw Problem.conflict();
                            if (!meta.sql()
                                    .sql(
                                            "SELECT EXISTS(SELECT 1 FROM app_meta.users WHERE id=?"
                                                + " AND role='USER')")
                                    .param(g.userId())
                                    .query(Boolean.class)
                                    .single()) throw Problem.invalid("일반 사용자를 선택하세요.");
                            String key = g.key();
                            if (key == null) {
                                String sql =
                                        g.enabled()
                                                ? "INSERT INTO"
                                                      + " app_meta.table_permissions(table_id,user_id)"
                                                      + " VALUES (?,?) ON CONFLICT DO NOTHING"
                                                : "DELETE FROM app_meta.table_permissions WHERE"
                                                      + " table_id=? AND user_id=?";
                                meta.sql().sql(sql).params(id, g.userId()).update();
                            } else {
                                if (!t.readOnlyReason().isEmpty())
                                    throw Problem.invalid(t.readOnlyReason());
                                var pk = t.primary().getFirst();
                                var actual =
                                        Jdbc.connection(
                                                        crud.pool(),
                                                        c -> data.locked(c, t, g.key()))
                                                .get(pk.name());
                                String sql =
                                        g.enabled()
                                                ? "INSERT INTO"
                                                      + " app_meta.row_permissions(table_id,user_id,row_key)"
                                                      + " VALUES (?,?,?) ON CONFLICT DO NOTHING"
                                                : "DELETE FROM app_meta.row_permissions WHERE"
                                                      + " table_id=? AND user_id=? AND row_key=?";
                                meta.sql()
                                        .sql(sql)
                                        .params(id, g.userId(), Records.keyPrefix(pk) + actual)
                                        .update();
                                key = audit.rowKey(pk.name(), actual);
                            }
                            audit.record(
                                    meta,
                                    actor.id(),
                                    id,
                                    key,
                                    operation,
                                    null,
                                    Map.of(
                                            "userId",
                                            g.userId(),
                                            "scope",
                                            g.key() == null ? "TABLE" : "ROW"));
                        });
    }
}
