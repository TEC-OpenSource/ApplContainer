package dev.applcontainer.data;

import static dev.applcontainer.data.Records.*;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.*;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.*;
import dev.applcontainer.web.Problem;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class DataService {
    private final Store meta, crud;
    private final Access access;
    private final DataRepository repo;
    private final MetadataRepository metadata;
    private final Audit audit;
    private final int max;

    public DataService(
            Store meta,
            Store crud,
            Access access,
            DataRepository repo,
            MetadataRepository metadata,
            Audit audit,
            @Value("${app.grid-limit}") int max) {
        this.meta = meta;
        this.crud = crud;
        this.access = access;
        this.repo = repo;
        this.metadata = metadata;
        this.audit = audit;
        if (max < 1 || max == Integer.MAX_VALUE) throw new IllegalArgumentException("GRID_LIMIT");
        this.max = max;
    }

    public Page page(long id, Integer limit, int offset) {
        int size = limit == null ? max : Math.min(max, limit);
        if (size < 1 || offset < 0) throw Problem.invalid("조회 범위를 확인하세요.");
        var actor = access.actor();
        return meta.tx().execute(status -> {
            var entry = access.entry(actor, id, false);
            var grants = access.keys(id, actor);
            return crud.transaction(c -> {
                repo.lockForRead(c, entry.name(), entry.relation());
                var table = metadata.inspect(c, entry.name());
                var values = repo.page(c, table, size + 1, offset);
                var rows = values.stream().limit(size).map(v -> row(table, v, actor, grants)).toList();
                return new Page(rows, values.size() > size, size, offset);
            });
        });
    }

    public Row change(long id, String operation, Change change) {
        var actor = access.actor();
        if (!operation.equals("UPDATE")) actor.requireAdmin();
        return audit.attempt(actor.id(), id, null, operation, () -> meta.tx().execute(status -> {
            var entry = access.entry(actor, id, false);
            var grants = access.keys(id, actor);
            return crud.transaction(c -> {
                repo.lockForRead(c, entry.name(), entry.relation());
                var table = metadata.inspect(c, entry.name());
                if (!table.readOnlyReason().isEmpty()) throw Problem.invalid(table.readOnlyReason());
                var pk = table.primary().getFirst();
                String key = change.key();
                Map<String, String> before = null;
                Map<String, String> after = null;
                boolean insert = operation.equals("INSERT");
                if (!insert) {
                    before = repo.locked(c, table, key);
                    var current = row(table, before, actor, grants);
                    if (!current.editable()) throw Problem.denied();
                    if (!current.revision().equals(change.revision())) throw Problem.conflict();
                    key = current.key();
                }
                if (operation.equals("DELETE")) {
                    repo.delete(c, table, key);
                    crud.sql().sql("DELETE FROM app_meta.row_permissions WHERE table_id=? AND row_key=?")
                            .params(id, keyPrefix(pk) + key).update();
                } else {
                    after = repo.write(c, table, key, change.values(), insert);
                    key = after.get(pk.name());
                }
                audit.record(crud, actor.id(), id, audit.rowKey(pk.name(), key), operation, before, after);
                return after == null ? null : row(table, after, actor, grants);
            });
        }));
    }

    private Row row(
            TableInfo t, Map<String, String> values, Access.Actor actor, Set<String> grants) {
        String key = t.primary().size() == 1 ? values.get(t.primary().getFirst().name()) : null;
        boolean editable =
                t.readOnlyReason().isEmpty()
                        && (actor.admin()
                                || grants.contains(keyPrefix(t.primary().getFirst()) + key));
        return new Row(values, key, revision(t.relation(), values), editable);
    }
}
