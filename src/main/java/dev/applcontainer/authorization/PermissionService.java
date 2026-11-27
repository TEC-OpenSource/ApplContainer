package dev.applcontainer.authorization;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.MetadataRepository;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@Transactional("policyTransactions")
public class PermissionService {
    public record Grant(long userId, String key, boolean enabled) {}

    public record UserItem(long id, String name) {}

    public record Permissions(
            List<UserItem> users,
            List<Long> tableUsers,
            boolean publicRead,
            List<Access.Mapping> mappings,
            List<String> attributes,
            long legacyAssignments) {}

    private final Store meta;
    private final Access access;
    private final Audit audit;
    private final MetadataRepository metadata;

    public PermissionService(Store meta, Access access, Audit audit, MetadataRepository metadata) {
        this.meta = meta;
        this.access = access;
        this.audit = audit;
        this.metadata = metadata;
    }

    public Permissions permissions(long id) {
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, false);
        return new Permissions(
                meta.statement(
                                "SELECT id,username FROM {users}.users WHERE active ORDER BY"
                                        + " username")
                        .query((r, i) -> new UserItem(r.getLong(1), r.getString(2)))
                        .list(),
                meta.statement(
                                "SELECT user_id FROM {tables}.table_permissions WHERE table_id=?"
                                        + " ORDER BY user_id")
                        .param(id)
                        .query(Long.class)
                        .list(),
                entry.publicRead(),
                access.mappings(id),
                meta.statement(
                                "SELECT DISTINCT attribute_key FROM {users}.user_attributes ORDER"
                                        + " BY attribute_key")
                        .query(String.class)
                        .list(),
                meta.statement("SELECT count(*) FROM {tables}.row_permissions WHERE table_id=?")
                        .param(id)
                        .query(Long.class)
                        .single());
    }

    public void change(long id, Grant g) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, true);
        if (g.key() != null || entry.publicRead()) throw Problem.invalid("사용자별 조회 설정을 확인하세요.");
        String sql =
                g.enabled()
                        ? "INSERT INTO {tables}.table_permissions(table_id,user_id) VALUES (?,?)"
                                + " ON CONFLICT DO NOTHING"
                        : "DELETE FROM {tables}.table_permissions WHERE table_id=? AND user_id=?";
        meta.statement(sql).params(id, g.userId()).update();
        audit.record(
                meta,
                actor.id(),
                id,
                null,
                g.enabled() ? "GRANT" : "REVOKE",
                null,
                Map.of("userId", g.userId()));
    }

    public void visibility(long id, boolean enabled) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, true);
        meta.statement("UPDATE {tables}.table_registry SET public_read=? WHERE id=?")
                .params(enabled, id)
                .update();
        audit.record(
                meta,
                actor.id(),
                id,
                null,
                "READ_POLICY",
                Map.of("publicRead", entry.publicRead()),
                Map.of("publicRead", enabled));
    }

    public void mapping(long id, Access.Mapping m, boolean remove) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, true);
        var old =
                access.mappings(id).stream()
                        .filter(
                                x ->
                                        x.attribute().equals(m.attribute())
                                                && x.column().equals(m.column()))
                        .findFirst();
        if (remove) {
            meta.statement(
                            "DELETE FROM {tables}.attribute_mappings WHERE table_id=? AND"
                                    + " attribute_key=? AND column_name=?")
                    .params(id, m.attribute(), m.column())
                    .update();
        } else {
            var table = metadata.inspect(entry.name());
            if (table.relation() != entry.relation()) throw Problem.conflict();
            if (!Access.Policy.compatible(table.column(m.column()))
                    || !meta.statement(
                                    "SELECT EXISTS(SELECT 1 FROM {users}.user_attributes WHERE"
                                            + " attribute_key=?)")
                            .param(m.attribute())
                            .query(Boolean.class)
                            .single()) throw Problem.invalid("텍스트 컬럼과 등록된 사용자 속성을 선택하세요.");
            meta.statement(
                            """
                            INSERT INTO {tables}.attribute_mappings(table_id,attribute_key,column_name,active) VALUES (?,?,?,?)
                            ON CONFLICT (table_id,attribute_key,column_name) DO UPDATE SET active=excluded.active,updated_at=now()
                            """)
                    .params(id, m.attribute(), m.column(), m.active())
                    .update();
        }
        audit.record(
                meta,
                actor.id(),
                id,
                null,
                remove ? "REMOVE_MAPPING" : "SET_MAPPING",
                old.isPresent() ? Map.of("mapping", old.get()) : null,
                remove ? null : Map.of("mapping", m));
    }
}
