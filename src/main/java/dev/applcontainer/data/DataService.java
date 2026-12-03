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
@org.springframework.transaction.annotation.Transactional("policyTransactions")
public class DataService {
    private final Store crud;
    private final Access access;
    private final DataRepository repo;
    private final MetadataRepository metadata;
    private final Audit audit;
    private final int max;

    @Value("${app.excel-limit}")
    private int excelLimit;

    public DataService(
            Store crud,
            Access access,
            DataRepository repo,
            MetadataRepository metadata,
            Audit audit,
            @Value("${app.grid-limit}") int max) {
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
        var entry = access.entry(actor, id, false);
        return crud.transaction(
                c -> {
                    repo.lockForRead(c, entry.name(), entry.relation());
                    var table = metadata.inspect(c, entry.name());
                    var values = repo.page(c, table, size + 1, offset);
                    var grants = access.policy(id, actor);
                    var rows =
                            values.stream()
                                    .limit(size)
                                    .map(v -> row(table, v, actor, grants))
                                    .toList();
                    return new Page(rows, values.size() > size, size, offset, entry.version());
                });
    }

    public Row change(long id, String operation, Change change) {
        var actor = access.actor();
        boolean insert = operation.equals("INSERT");
        if (insert) actor.requireAdmin();
        var entry = access.entry(actor, id, false);
        if (change.version() != entry.version()) throw Problem.conflict();
        return audit.attempt(
                actor.id(),
                id,
                null,
                operation,
                () ->
                        crud.transaction(
                                c -> {
                                    repo.lockForRead(c, entry.name(), entry.relation());
                                    var table = metadata.inspect(c, entry.name());
                                    if (!table.readOnlyReason().isEmpty())
                                        throw Problem.invalid(table.readOnlyReason());
                                    var pk = table.primary().getFirst();
                                    String key = change.key();
                                    Map<String, String> before = null, after = null;
                                    if (!insert) before = repo.locked(c, table, key);
                                    var grants = access.policy(id, actor);
                                    if (!insert) {
                                        var current = row(table, before, actor, grants);
                                        if (!current.editable()) throw Problem.denied();
                                        if (!current.revision().equals(change.revision()))
                                            throw Problem.conflict();
                                        key = current.key();
                                    }
                                    if (operation.equals("DELETE")) repo.delete(c, table, key);
                                    else {
                                        if (change.values() == null)
                                            throw Problem.invalid("변경할 값을 입력하세요.");
                                        if (!actor.admin()
                                                && grants.mappings().stream()
                                                        .anyMatch(
                                                                m ->
                                                                        change.values()
                                                                                .containsKey(
                                                                                        m
                                                                                                .column())))
                                            throw Problem.denied();
                                        after = repo.write(c, table, key, change.values(), insert);
                                        if (!actor.admin() && !grants.permits(table, after))
                                            throw Problem.denied();
                                        key = after.get(pk.name());
                                    }
                                    audit.record(
                                            crud,
                                            actor.id(),
                                            id,
                                            audit.rowKey(pk.name(), key),
                                            operation,
                                            before,
                                            after);
                                    return after == null ? null : row(table, after, actor, grants);
                                }));
    }

    public ExcelRows.Preview previewExcel(long id, long version, byte[] bytes) {
        return previewFile(id, version, UploadFormat.XLSX, bytes);
    }

    public ExcelRows.Preview previewFile(long id, long version, UploadFormat format, byte[] bytes) {
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, false);
        if (entry.version() != version) throw Problem.conflict();
        return crud.transaction(
                c -> {
                    repo.lockForRead(c, entry.name(), entry.relation());
                    var table = metadata.inspect(c, entry.name());
                    if (!table.readOnlyReason().isEmpty())
                        throw Problem.invalid(table.readOnlyReason());
                    return format.read(bytes, table, excelLimit).preview();
                });
    }

    public int importExcel(long id, long version, UUID requestId, byte[] bytes) {
        return importFile(id, version, requestId, UploadFormat.XLSX, bytes);
    }

    public int importFile(long id, long version, UUID requestId, UploadFormat format, byte[] bytes) {
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, false);
        if (version != entry.version()) throw Problem.conflict();
        String hash = Records.digest(bytes);
        return audit.attempt(
                actor.id(),
                id,
                null,
                format.auditOperation,
                () ->
                        crud.transaction(
                                c -> {
                                    repo.lockForRead(c, entry.name(), entry.relation());
                                    var table = metadata.inspect(c, entry.name());
                                    if (!table.readOnlyReason().isEmpty())
                                        throw Problem.invalid(table.readOnlyReason());
                                    var parsed = format.read(bytes, table, excelLimit);
                                    if (!parsed.errors().isEmpty())
                                        throw new ExcelRows.Invalid(parsed.errors());
                                    var rows = parsed.rows();
                                    int claimed =
                                            crud.statement(
                                                            """
                                                            INSERT INTO {tables}.import_requests(table_id,request_id,fingerprint,row_count)
                                                            VALUES (?,?,?,?) ON CONFLICT DO NOTHING
                                                            """)
                                                    .params(id, requestId, hash, rows.size())
                                                    .update();
                                    if (claimed == 0) {
                                        return crud.statement(
                                                        "SELECT row_count FROM"
                                                                + " {tables}.import_requests WHERE"
                                                                + " table_id=? AND request_id=? AND"
                                                                + " fingerprint=?")
                                                .params(id, requestId, hash)
                                                .query(Integer.class)
                                                .optional()
                                                .orElseThrow(Problem::conflict);
                                    }
                                    var pk = table.primary().getFirst();
                                    for (var after : repo.insertBatch(c, table, rows)) {
                                        audit.group(
                                                crud,
                                                actor.id(),
                                                id,
                                                audit.rowKey(pk.name(), after.get(pk.name())),
                                                "INSERT",
                                                null,
                                                after,
                                                requestId);
                                    }
                                    audit.group(
                                            crud,
                                            actor.id(),
                                            id,
                                            null,
                                            format.auditOperation,
                                            null,
                                            Map.of("count", rows.size()),
                                            requestId);
                                    return rows.size();
                                }));
    }

    private Row row(
            TableInfo t, Map<String, String> values, Access.Actor actor, Access.Policy grants) {
        String key = t.primary().size() == 1 ? values.get(t.primary().getFirst().name()) : null;
        boolean editable =
                t.readOnlyReason().isEmpty() && (actor.admin() || grants.permits(t, values));
        return new Row(values, key, revision(t.relation(), values), editable);
    }
}
