package dev.applcontainer.authorization;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@Transactional("policyTransactions")
public class UserService {
    public record Account(
            long id,
            String username,
            String role,
            boolean active,
            boolean mainAdmin,
            boolean imManaged,
            boolean imEmployed,
            String externalId,
            String updatedAt,
            Map<String, String> attributes) {}

    public record Update(
            String role,
            boolean active,
            String externalId,
            String updatedAt,
            Map<String, String> attributes) {}

    private final Store meta;
    private final Access access;
    private final Audit audit;

    public UserService(Store meta, Access access, Audit audit) {
        this.meta = meta;
        this.access = access;
        this.audit = audit;
    }

    private List<Account> accounts(Long id) {
        var sql =
                meta.statement(
                        "SELECT id,username,role,active,main_admin,external_id,updated_at,im_managed,im_employed"
                                + " FROM {users}.users "
                                + (id == null ? "ORDER BY username" : "WHERE id=? FOR UPDATE"));
        if (id != null) sql = sql.param(id);
        return sql.query(
                        (r, i) ->
                                new Account(
                                        r.getLong(1),
                                        r.getString(2),
                                        r.getString(3),
                                        r.getBoolean(4),
                                        r.getBoolean(5),
                                        r.getBoolean(8),
                                        r.getBoolean(9),
                                        r.getString(6),
                                        r.getTimestamp(7).toInstant().toString(),
                                        access.attributes(r.getLong(1))))
                .list();
    }

    public List<Account> list() {
        access.actor().requireAdmin();
        return accounts(null);
    }

    public record ColumnUpdate(List<String> previous, List<String> columns) {}

    public List<String> columns() {
        access.actor().requireAdmin();
        return meta.statement("SELECT attribute_key FROM {users}.user_attribute_columns ORDER BY position")
                .query(String.class).list();
    }

    public void changeColumns(ColumnUpdate update) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var current = columns();
        if (!current.equals(update.previous())) throw Problem.conflict();
        var keys = update.columns();
        if (keys == null || keys.stream().anyMatch(key -> key == null || key.isBlank() || key.length() > 128)
                || new HashSet<>(keys).size() != keys.size())
            throw Problem.invalid("속성 이름은 1~128자로 입력하고 중복을 제거하세요.");
        if (!keys.contains("사번")) throw Problem.invalid("공통 속성 목록에 사번을 포함하세요.");
        if (current.equals(keys)) return;
        meta.statement("DELETE FROM {users}.user_attribute_columns").update();
        for (int i = 0; i < keys.size(); i++)
            meta.statement("INSERT INTO {users}.user_attribute_columns(position, attribute_key) VALUES (?,?)")
                    .params(i + 1, keys.get(i)).update();
        audit.record(meta, actor.id(), null, null, "USER_ATTRIBUTE_COLUMNS",
                Map.of("columns", current), Map.of("columns", keys));
    }

    public void change(long id, Update update) {
        access.fence(true);
        var actor = access.actor();
        actor.requireAdmin();
        var old = accounts(id).stream().findFirst().orElseThrow(Problem::denied);
        if (!old.updatedAt().equals(update.updatedAt())) throw Problem.conflict();
        if (update.role() == null
                || !Set.of("ADMIN", "USER").contains(update.role())
                || update.attributes() == null
                || update.attributes().size() > 128
                || update.attributes().entrySet().stream()
                        .anyMatch(
                                e ->
                                        e.getKey().isBlank()
                                                || e.getKey().length() > 128
                                                || e.getValue() != null
                                                        && e.getValue().length() > 4096))
            throw Problem.invalid("사용자 정보 형식을 확인하세요.");
        if (!actor.mainAdmin() && (!old.role().equals(update.role())
                || old.role().equals("ADMIN") && old.active() != update.active()))
            throw Problem.denied();
        if (old.mainAdmin() && (!update.active() || !update.role().equals("ADMIN")))
            throw Problem.denied();
        meta.statement(
                        "UPDATE {users}.users SET"
                            + " role=?,active=?,external_id=?,updated_at=" + (meta.names().mysql() ? "CURRENT_TIMESTAMP(6)" : "clock_timestamp()") + " WHERE"
                            + " id=?")
                .params(update.role(), update.active(), update.externalId(), id)
                .update();
        if (!old.attributes().equals(update.attributes())) {
            meta.statement("DELETE FROM {users}.user_attributes WHERE user_id=?")
                    .param(id)
                    .update();
            update.attributes()
                    .forEach(
                            (key, value) ->
                                    meta.statement(
                                                    "INSERT INTO {users}.user_attributes VALUES"
                                                            + " (?,?,?)")
                                            .params(id, key, value)
                                            .update());
        }
        String target = String.valueOf(id);
        if (!old.role().equals(update.role()))
            audit.record(
                    meta,
                    actor.id(),
                    null,
                    target,
                    update.role().equals("ADMIN") ? "GRANT_ADMIN" : "REVOKE_ADMIN",
                    Map.of("role", old.role()),
                    Map.of("role", update.role()));
        if (old.active() != update.active())
            audit.record(
                    meta,
                    actor.id(),
                    null,
                    target,
                    update.active() ? "ACTIVATE_ACCOUNT" : "DEACTIVATE_ACCOUNT",
                    Map.of("active", old.active()),
                    Map.of("active", update.active()));
        var changed = new TreeSet<>(old.attributes().keySet());
        changed.addAll(update.attributes().keySet());
        changed.removeIf(
                k ->
                        old.attributes().containsKey(k) == update.attributes().containsKey(k)
                                && Objects.equals(
                                        old.attributes().get(k), update.attributes().get(k)));
        audit.record(
                meta,
                actor.id(),
                null,
                target,
                "USER_UPDATE",
                null,
                Map.of(
                        "changedAttributes",
                        changed,
                        "externalIdChanged",
                        !Objects.equals(old.externalId(), update.externalId())));
    }
}
