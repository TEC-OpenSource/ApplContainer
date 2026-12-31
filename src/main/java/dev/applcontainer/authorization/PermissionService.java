package dev.applcontainer.authorization;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.data.DataRepository;
import dev.applcontainer.data.Records;
import dev.applcontainer.database.Dialect;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.MetadataRepository;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@Transactional("policyTransactions")
public class PermissionService {
    // IM 조회에서 누락돼도 active는 유지되므로 재직 여부까지 확인함. 기존 권한은 해제할 수 있도록 목록에 남김
    private static final String ACTIVE = "u.active AND (NOT u.im_managed OR u.im_employed)";

    public record Grant(long userId, String key, boolean enabled) {}

    public record UserItem(long id, String name, boolean active, String role) {}

    public record RowGrant(long userId, String key) {}

    public record RowChange(long userId, String key, long version) {}

    public record Permissions(
            List<UserItem> users,
            List<Long> tableUsers,
            boolean publicRead,
            Access.EditMode editMode,
            List<Access.Mapping> mappings,
            List<String> attributes,
            List<RowGrant> rowGrants,
            long legacyAssignments) {}

    private final Store app;
    private final Store ddl;
    private final DataRepository rows;
    private final Dialect dialect;
    private final Access access;
    private final Audit audit;
    private final MetadataRepository metadata;

    public PermissionService(Store app, Store ddl, DataRepository rows, Dialect dialect,
            Access access, Audit audit, MetadataRepository metadata) {
        this.ddl = ddl;
        this.rows = rows;
        this.dialect = dialect;
        this.app = app;
        this.access = access;
        this.audit = audit;
        this.metadata = metadata;
    }

    public Permissions permissions(long id) {
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, false);
        return new Permissions(
                app.statement(
                                "SELECT u.id,u.username," + ACTIVE + ",u.role FROM {users}.users u ORDER BY u.username")
                        .query((r, i) -> new UserItem(r.getLong(1), r.getString(2), r.getBoolean(3), r.getString(4)))
                        .list(),
                app.statement(
                                "SELECT user_id FROM {policies}.table_permissions WHERE table_id=?"
                                        + " ORDER BY user_id")
                        .param(id)
                        .query(Long.class)
                        .list(),
                entry.publicRead(),
                entry.editMode(),
                access.mappings(id),
                app.statement(
                                "SELECT DISTINCT attribute_key FROM {users}.user_attributes ORDER"
                                        + " BY attribute_key")
                        .query(String.class)
                        .list(),
                rowGrants(id),
                app.statement("SELECT count(*) FROM {policies}.row_permissions WHERE table_id=?")
                        .param(id)
                        .query(Long.class)
                        .single());
    }

    private List<RowGrant> rowGrants(long id) {
        return app.statement(
                        "SELECT user_id,key_value FROM {policies}.row_edit_grants WHERE table_id=?"
                            + " ORDER BY user_id,key_value")
                .param(id)
                .query((r, i) -> new RowGrant(r.getLong(1), r.getString(2)))
                .list();
    }

    public void assignRow(long id, RowChange change, boolean remove) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, true);
        if (entry.editMode() != Access.EditMode.ROW) throw Problem.conflict();
        if (change.version() != entry.version()) throw Problem.conflict();
        if (change.key() == null) throw Problem.invalid("행의 기본 키를 입력하세요.");
        if (!remove) {
            boolean eligible =
                    app.statement(
                                    """
                                    SELECT EXISTS(SELECT 1 FROM {users}.users u WHERE u.id=? AND %s AND u.role='USER'
                                      AND (? OR EXISTS (SELECT 1 FROM {policies}.table_permissions p WHERE p.table_id=? AND p.user_id=u.id)))
                                    """.formatted(ACTIVE))
                            .params(change.userId(), entry.publicRead(), id)
                            .query(Boolean.class)
                            .single();
            if (!eligible) throw Problem.invalid("조회 권한이 있는 활성 사용자를 선택하세요.");
        }
        ddl.transaction(
                c -> {
                    rows.lockForRead(c, entry.name(), entry.relation());
                    var table = metadata.inspect(c, entry.name());
                    if (!table.readOnlyReason().isEmpty())
                        throw Problem.invalid(table.readOnlyReason());
                    var pk = table.primary().getFirst();
                    String key = change.key();
                    int changed;
                    if (remove) {
                        changed =
                                ddl.statement(
                                                "DELETE FROM {policies}.row_edit_grants WHERE"
                                                    + " table_id=? AND user_id=? AND key_type=? AND"
                                                    + " key_value=?")
                                        .params(id, change.userId(), Records.keyPrefix(pk), key)
                                        .update();
                    } else {
                        key = rows.forGrant(c, table, key).get(pk.name());
                        if (!dialect.mysql()) {
                            ddl.statement(
                                            "SELECT {policies}.attach_row_grant_triggers(CAST(? AS"
                                                    + " oid)::regclass)")
                                    .param(entry.relation())
                                    .query((r, i) -> true)
                                    .single();
                            try (var st = c.createStatement()) {
                                st.execute("SET LOCAL TIME ZONE 'UTC'");
                            }
                        }
                        String column = dialect.quote(pk.name());
                        String sql =
                                ddl.names()
                                                .sql(
                                                        "INSERT INTO"
                                                            + " {policies}.row_edit_grants(table_id,user_id,key_type,key_name,key_value,db_key)")
                                        + " SELECT ?,?,?,?,?,"
                                        + (dialect.mysql()
                                                ? "CAST(" + column + " AS BINARY)"
                                                : "to_jsonb(" + column + ")")
                                        + " FROM "
                                        + dialect.rows(entry.name())
                                        + " WHERE "
                                        + column
                                        + "=?"
                                        + (dialect.mysql()
                                                ? " ON DUPLICATE KEY UPDATE"
                                                        + " key_name=" + dialect.quote(app.names().physical("row_edit_grants")) + ".key_name"
                                                : " ON CONFLICT DO NOTHING");
                        changed =
                                ddl.sql()
                                        .sql(sql)
                                        .params(
                                                id,
                                                change.userId(),
                                                Records.keyPrefix(pk),
                                                pk.name(),
                                                key,
                                                pk.bind(key))
                                        .update();
                    }
                    if (changed > 0) {
                        var assignee = Map.of("userId", change.userId());
                        audit.record(
                                ddl,
                                actor.id(),
                                id,
                                audit.rowKey(pk.name(), key),
                                remove ? "REVOKE_ROW_EDIT" : "GRANT_ROW_EDIT",
                                remove ? assignee : null,
                                remove ? null : assignee);
                    }
                    return null;
                });
    }

    public void change(long id, Grant g) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, true);
        if (g.key() != null || entry.publicRead()) throw Problem.invalid("사용자별 조회 설정을 확인하세요.");
        if (g.enabled() && !app.statement(
                        "SELECT EXISTS(SELECT 1 FROM {users}.users u WHERE u.id=? AND " + ACTIVE + ")")
                .param(g.userId())
                .query(Boolean.class)
                .single()) throw Problem.invalid("활성 사용자를 선택하세요. 사용자 상태가 바뀌었다면 새로고침하세요.");
        String sql =
                g.enabled()
                        ? "INSERT INTO {policies}.table_permissions(table_id,user_id) VALUES (?,?)"
                                + (dialect.mysql()
                                        ? " ON DUPLICATE KEY UPDATE"
                                              + " user_id=" + dialect.quote(app.names().physical("table_permissions")) + ".user_id"
                                        : " ON CONFLICT DO NOTHING")
                        : "DELETE FROM {policies}.table_permissions WHERE table_id=? AND user_id=?";
        app.statement(sql).params(id, g.userId()).update();
        audit.record(
                app,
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
        app.statement("UPDATE {policies}.table_registry SET public_read=? WHERE id=?")
                .params(enabled, id)
                .update();
        audit.record(
                app,
                actor.id(),
                id,
                null,
                "READ_POLICY",
                Map.of("publicRead", entry.publicRead()),
                Map.of("publicRead", enabled));
    }

    public record ModeChange(Access.EditMode previous, Access.EditMode mode) {}

    public void editMode(long id, ModeChange change) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, true);
        if (change.mode() == null) throw Problem.invalid("수정·삭제 권한 방식을 선택하세요.");
        if (change.previous() != entry.editMode()) throw Problem.conflict();
        if (change.mode() == entry.editMode()) return;
        app.statement("UPDATE {policies}.table_registry SET edit_mode=? WHERE id=?")
                .params(change.mode().name(), id).update();
        audit.record(app, actor.id(), id, null, "EDIT_POLICY",
                Map.of("mode", entry.editMode()), Map.of("mode", change.mode()));
    }

    public void mapping(long id, Access.Mapping m, boolean remove) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, true);
        if (entry.editMode() != Access.EditMode.ATTRIBUTE) throw Problem.conflict();
        var old =
                access.mappings(id).stream()
                        .filter(
                                x ->
                                        x.attribute().equals(m.attribute())
                                                && x.column().equals(m.column()))
                        .findFirst();
        if (remove) {
            app.statement(
                            "DELETE FROM {policies}.attribute_mappings WHERE table_id=? AND"
                                    + " attribute_key=? AND column_name=?")
                    .params(id, m.attribute(), m.column())
                    .update();
        } else {
            var table = metadata.inspect(entry.name());
            if (table.relation() != entry.relation()) throw Problem.conflict();
            if (!Access.Policy.compatible(table.column(m.column()))
                    || !app.statement(
                                    "SELECT EXISTS(SELECT 1 FROM {users}.user_attributes WHERE"
                                            + " attribute_key=?)")
                            .param(m.attribute())
                            .query(Boolean.class)
                            .single()) throw Problem.invalid("텍스트 컬럼과 등록된 사용자 속성을 선택하세요.");
            app.statement(
                            """
                            INSERT INTO {policies}.attribute_mappings(table_id,attribute_key,column_name,active) VALUES (?,?,?,?)
                            """
                                    + (dialect.mysql()
                                            ? " ON DUPLICATE KEY UPDATE"
                                                    + " active=?,updated_at=CURRENT_TIMESTAMP(6)"
                                            : " ON CONFLICT (table_id,attribute_key,column_name) DO"
                                                    + " UPDATE SET"
                                                    + " active=excluded.active,updated_at=now()"))
                    .params(
                            dialect.mysql()
                                    ? new Object[] {
                                        id, m.attribute(), m.column(), m.active(), m.active()
                                    }
                                    : new Object[] {id, m.attribute(), m.column(), m.active()})
                    .update();
        }
        audit.record(
                app,
                actor.id(),
                id,
                null,
                remove ? "REMOVE_MAPPING" : "SET_MAPPING",
                old.isPresent() ? Map.of("mapping", old.get()) : null,
                remove ? null : Map.of("mapping", m));
    }
}
