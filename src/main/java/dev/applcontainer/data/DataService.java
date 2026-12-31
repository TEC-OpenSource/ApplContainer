package dev.applcontainer.data;

import static dev.applcontainer.data.Records.*;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.audit.EventContext;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.*;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.*;
import dev.applcontainer.sql.MutationParser;
import dev.applcontainer.table.TableService.Details;
import dev.applcontainer.web.Problem;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.stereotype.Service;
import org.springframework.util.unit.DataSize;

import java.util.*;

@Service
@org.springframework.transaction.annotation.Transactional("policyTransactions")
public class DataService {
    private final Store crud;
    private final Access access;
    private final DataRepository repo;
    private final GridCache grid;
    private final MetadataRepository metadata;
    private final Audit audit;
    private final UpdateUndoRepository updates;
    private final BulkMutations bulkMutations;
    private final ExcelUpload uploads;
    private final int max;
    private final long excelUncompressedBytes;

    @Value("${app.excel-limit}")
    private int excelLimit;

    public DataService(
            Store crud,
            Access access,
            DataRepository repo,
            GridCache grid,
            MetadataRepository metadata,
            Audit audit,
            UpdateUndoRepository updates,
            BulkMutations bulkMutations,
            ExcelUpload uploads,
            @Value("${app.excel-uncompressed-limit}") DataSize excelUncompressedLimit,
            @Value("${app.grid-limit}") int max) {
        this.crud = crud;
        this.access = access;
        this.repo = repo;
        this.grid = grid;
        this.metadata = metadata;
        this.audit = audit;
        this.updates = updates;
        this.bulkMutations = bulkMutations;
        this.uploads = uploads;
        this.excelUncompressedBytes = excelUncompressedLimit.toBytes();
        if (excelUncompressedBytes < 1) throw new IllegalArgumentException("EXCEL_UNCOMPRESSED_LIMIT");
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
                    var grants = access.policy(entry, actor);
                    var rows =
                            values.stream()
                                    .limit(size)
                                    .map(v -> row(table, v, actor, grants))
                                    .toList();
                    return page(c, table, actor, entry, grants, rows, values.size() > size, size, offset);
                });
    }

    public record Grid(Details details, Page page, String snapshot) {}

    public Grid grid(long id, int offset, String snapshot, boolean refresh) {
        if (offset < 0 || offset >= max || offset > 0 && (refresh || snapshot == null))
            throw Problem.invalid("조회 범위를 확인하세요.");
        var actor = access.actor();
        var entry = access.entry(actor, id, false);
        return crud.transaction(c -> {
            repo.lockForRead(c, entry.name(), entry.relation());
            var grants = access.policy(entry, actor);
            if (refresh) grid.refresh(id);
            var view = grid.read(entry, actor, grants, max, offset, snapshot);
            var table = view.table();
            var rows = view.slice().values().stream()
                    .map(value -> row(table, value.fields(), actor, grants, value.revision()))
                    .toList();
            var page = page(c, table, actor, entry, grants, rows, view.slice().more(), max, offset);
            var details = offset == 0 ? Details.forEntry(entry, table, grants.mappings()) : null;
            return new Grid(details, page, view.snapshot());
        });
    }

    private Page page(java.sql.Connection c, TableInfo table, Access.Actor actor, Access.Entry entry,
            Access.Policy grants, List<Row> rows, boolean limited, int limit, int offset) throws java.sql.SQLException {
        boolean writable = table.readOnlyReason().isEmpty();
        boolean canInsert = actor.admin() && writable;
        boolean canEditRows = rows.stream().anyMatch(Row::editable)
                || writable && (limited || offset > 0)
                        && (actor.admin() || repo.hasEditableRow(c, table, grants));
        return new Page(rows, limited, limit, offset, entry.version(), canInsert, canEditRows);
    }

    // 업무 데이터와 권한 조회의 트랜잭션이 달라 업무 데이터 커밋 후에만 캐시를 갱신
    private <T> T write(long id, ConnectionCallback<T> work) {
        T result = crud.transaction(work);
        grid.changed(id);
        return result;
    }

    public Row change(long id, String operation, Change change) {
        return mutate(id, operation, change, false, null).row();
    }

    public Row editorUpdate(long id, Change change) {
        return mutate(id, "UPDATE", change, true, null).row();
    }

    public AppliedBulk editorDelete(long id, Change change) {
        return new AppliedBulk(1, mutate(id, "DELETE", change, true, null).deletion());
    }

    public Row undo(long id, Undo undo) {
        if (undo == null || undo.operationId() == null || undo.beforeRevision() == null || undo.change() == null
                || undo.change().key() == null || undo.change().revision() == null || undo.change().values() == null)
            throw Problem.invalid("되돌릴 수정을 확인하세요.");
        try {
            return mutate(id, "UNDO_UPDATE", undo.change(), false, undo).row();
        } catch (Problem problem) {
            if (problem.status == org.springframework.http.HttpStatus.CONFLICT) throw new Problem.StaleUndo();
            throw problem;
        }
    }

    private record Mutated(Row row, BulkUndo deletion) {}

    private Mutated mutate(long id, String operation, Change change, boolean offerUndo, Undo undo) {
        var actor = access.actor();
        boolean insert = operation.equals("INSERT");
        if (insert) actor.requireAdmin();
        return audit.attempt(
                actor.id(),
                id,
                null,
                operation,
                () -> {
                    var entry = access.entry(actor, id, false);
                    if (change.version() != entry.version()) throw Problem.conflict();
                    return write(id,
                        c -> {
                            repo.lockForRead(c, entry.name(), entry.relation());
                            var table = metadata.inspect(c, entry.name());
                            if (!table.readOnlyReason().isEmpty())
                                throw Problem.invalid(table.readOnlyReason());
                            var pk = table.primary().getFirst();
                            String key = change.key();
                            Map<String, String> before = null, after = null;
                            if (!insert) {
                                // 화면을 연 뒤 담당자가 바뀔 수 있어 행 잠금을 얻은 뒤 DB의 현재 값으로 권한과 충돌을 확인
                                EventContext.stage("ROW_LOCK");
                                before = repo.locked(c, table, key);
                                EventContext.stage(operation);
                            }
                            var grants = access.policy(entry, actor);
                            if (!insert) {
                                var current = row(table, before, actor, grants);
                                if (!current.editable()) throw Problem.denied();
                                if (!current.revision().equals(change.revision()))
                                    throw Problem.conflict();
                                key = current.key();
                            }
                            if (operation.equals("DELETE"))
                                return new Mutated(null, bulkMutations.delete(c, actor, entry, table,
                                        List.of(before), null, offerUndo));
                            if (change.values() == null)
                                throw Problem.invalid("변경할 값을 입력하세요.");
                            if (undo != null) updates.consume(c, table, actor.id(), id, undo);
                            checkMappedColumns(actor, grants, change.values());
                            after = repo.write(c, table, key, change.values(), insert);
                            if (insert) updates.invalidateDeleted(id, table, List.of(after));
                            if (!actor.admin() && !grants.permits(table, after))
                                throw Problem.denied();
                            key = after.get(pk.name());
                            Row result = row(table, after, actor, grants);
                            UUID operationId = undo == null ? null : undo.operationId();
                            if (undo != null && !updates.rowDigest(after).equals(undo.beforeRevision()))
                                throw Problem.conflict();
                            if (offerUndo) {
                                var previous = new LinkedHashMap<String, String>();
                                for (var column : table.columns()) {
                                    String name = column.name();
                                    if (column.editable() && !Objects.equals(before.get(name), after.get(name)))
                                        previous.put(name, before.get(name));
                                }
                                if (!previous.isEmpty()) {
                                    operationId = UUID.randomUUID();
                                    var inverse = new Change(entry.version(), key, result.revision(), previous);
                                    var receipt = new Undo(operationId, updates.rowDigest(before), inverse);
                                    updates.remember(c, table, actor.id(), id, receipt);
                                    result = result.withUndo(receipt);
                                }
                            }
                            audit.group(crud, actor.id(), id, audit.rowKey(pk.name(), key),
                                    operation, before, after, operationId);
                            return new Mutated(result, null);
                        });
                });
    }

    private void checkMappedColumns(Access.Actor actor, Access.Policy grants, Map<String, String> values) {
        if (!actor.admin() && grants.mappings().stream().anyMatch(m -> values.containsKey(m.column())))
            throw Problem.denied();
    }

    public record SqlInput(long version, String sql) {}

    public record BulkApply(long version, String sql, UUID confirmation) {}

    public record MutationPreview(String operation, Map<String, String> before, Change change, BulkMutations.Preview bulk) {}

    public MutationPreview previewSql(long id, SqlInput input) {
        var actor = access.actor();
        EventContext.stage("SQL_VALIDATION");
        return sqlMutation(actor, id, input, new MutationParser(input.sql(), crud.names().mysql()), null);
    }

    public record AppliedBulk(int count, BulkUndo undo) {}

    public AppliedBulk applyBulk(long id, BulkApply input) {
        if (input == null || input.confirmation() == null) throw Problem.invalid("변경 내용을 먼저 확인하세요.");
        var actor = access.actor();
        EventContext.stage("SQL_VALIDATION");
        var parser = new MutationParser(input.sql(), crud.names().mysql());
        return audit.attempt(actor.id(), id, null, parser.at("DELETE") ? "BULK_DELETE" : "BULK_UPDATE", () -> {
            var result = sqlMutation(actor, id, new SqlInput(input.version(), input.sql()), parser, input.confirmation()).bulk();
            grid.changed(id);
            return new AppliedBulk(result.count(), result.undo());
        });
    }

    public int undoBulk(long id, BulkUndo receipt) {
        if (receipt == null || receipt.operationId() == null || receipt.rows() == null || receipt.rows().isEmpty()
                || receipt.rows().size() > max) throw Problem.invalid("되돌릴 일괄 수정을 확인하세요.");
        var actor = access.actor();
        return audit.attempt(actor.id(), id, null, "UNDO_BULK_UPDATE", () -> {
            var entry = access.entry(actor, id, false);
            if (entry.version() != receipt.version()) throw new Problem.StaleUndo();
            try {
                return write(id, c -> {
                    repo.lockForRead(c, entry.name(), entry.relation());
                    var table = metadata.inspect(c, entry.name());
                    if (!table.readOnlyReason().isEmpty()) throw Problem.conflict();
                    var grants = access.policy(entry, actor);
                    int count = receipt.rows().size();
                    for (int slot = 0; slot < count; slot++) {
                        var undo = receipt.rows().get(slot);
                        if (undo == null || !receipt.operationId().equals(undo.operationId()) || undo.beforeRevision() == null
                                || undo.change() == null) throw Problem.conflict();
                        var change = undo.change();
                        if (change.version() != entry.version() || change.key() == null || change.values() == null
                                || change.revision() == null) throw Problem.conflict();
                        var current = repo.locked(c, table, change.key());
                        if (!actor.admin() && !grants.permits(table, current)) throw Problem.denied();
                        checkMappedColumns(actor, grants, change.values());
                        if (!revision(table.relation(), current).equals(change.revision())) throw Problem.conflict();
                        updates.consume(c, table, actor.id(), id, undo, slot, count);
                        var restored = repo.write(c, table, change.key(), change.values(), false);
                        if (!actor.admin() && !grants.permits(table, restored)) throw Problem.denied();
                        if (!updates.rowDigest(restored).equals(undo.beforeRevision())) throw Problem.conflict();
                        audit.group(crud, actor.id(), id, audit.rowKey(table.primary().getFirst().name(), change.key()),
                                "UNDO_BULK_UPDATE_ROW", current, restored, receipt.operationId());
                    }
                    audit.group(crud, actor.id(), id, null, "UNDO_BULK_UPDATE", null, Map.of("count", count), receipt.operationId());
                    return count;
                });
            } catch (Problem problem) {
                if (problem.status == org.springframework.http.HttpStatus.CONFLICT) throw new Problem.StaleUndo();
                throw problem;
            }
        });
    }

    public record Restored(int count, Row row) {}

    public Restored undoDelete(long id, BulkUndo receipt) {
        if (receipt == null || receipt.operationId() == null || receipt.rows() == null || receipt.rows().isEmpty()
                || receipt.rows().size() > max) throw Problem.invalid("되돌릴 삭제 내역을 확인하세요.");
        var actor = access.actor();
        var first = receipt.rows().getFirst();
        boolean bulk = receipt.rows().size() > 1 || first != null && first.change() != null
                && "BULK_DELETE".equals(first.change().revision());
        return audit.attempt(actor.id(), id, null, bulk ? "UNDO_BULK_DELETE" : "UNDO_DELETE", () -> {
            var entry = access.entry(actor, id, false);
            if (entry.version() != receipt.version()) throw new Problem.StaleUndo();
            return write(id, c -> {
                repo.lockForRead(c, entry.name(), entry.relation());
                var table = metadata.inspect(c, entry.name());
                if (!table.readOnlyReason().isEmpty()) throw new Problem.StaleUndo();
                var grants = access.policy(entry, actor);
                var single = bulkMutations.restore(c, actor, entry, table, grants, receipt, bulk);
                return new Restored(receipt.rows().size(), bulk ? null : row(table, single, actor, grants));
            });
        });
    }

    private MutationPreview sqlMutation(Access.Actor actor, long id, SqlInput input, MutationParser parser, UUID confirmation) {
        var entry = access.entry(actor, id, false);
        if (entry.version() != input.version()) throw Problem.conflict();
        return crud.transaction(c -> {
            repo.lockForRead(c, entry.name(), entry.relation());
            var table = metadata.inspect(c, entry.name());
            if (!table.readOnlyReason().isEmpty()) throw Problem.invalid(table.readOnlyReason());
            EventContext.stage("SQL_VALIDATION");
            var command = parser.parse(table);
            String operation = "BULK_" + command.operation();
            EventContext.stage(confirmation == null ? "MUTATION_PREVIEW" : operation);
            boolean insert = command.operation().equals("INSERT");
            boolean bulk = !insert && !table.primary().getFirst().name().equals(command.conditionColumn());
            if (confirmation != null && !bulk) throw Problem.invalid("조건부 일괄 수정 또는 삭제를 확인하세요.");
            Row current = null;
            if (insert) actor.requireAdmin();
            else {
                var grants = access.policy(entry, actor);
                checkMappedColumns(actor, grants, command.values());
                if (bulk) {
                    if (command.operation().equals("UPDATE")) repo.bindInputs(table, command.values(), false);
                    return new MutationPreview(operation, null, null, bulkMutations.run(c, actor, entry,
                            table, grants, command, input.sql(), max, confirmation));
                }
                current = row(table, repo.locked(c, table, command.conditionValue()), actor, grants);
                if (!current.editable()) throw Problem.denied();
                if (command.operation().equals("DELETE")) repo.checkDeletion(c, table, List.of(current.values()));
            }
            if (!command.operation().equals("DELETE")) repo.bindInputs(table, command.values(), insert);
            var change = new Change(entry.version(), current == null ? null : current.key(),
                    current == null ? null : current.revision(), command.values());
            return new MutationPreview(command.operation(), current == null ? null : current.values(), change, null);
        });
    }

    public ExcelRows.Preview previewExcel(long id, long version, byte[] bytes) {
        return previewFile(id, version, UploadFormat.XLSX, bytes);
    }

    public ExcelRows.Preview previewFile(long id, long version, UploadFormat format, byte[] bytes) {
        var actor = access.actor();
        actor.requireAdmin();
        var entry = access.entry(actor, id, false);
        if (entry.version() != version) throw Problem.conflict();
        return uploads.withFile(format, bytes, actor.name(), file -> crud.transaction(
                c -> {
                    repo.lockForRead(c, entry.name(), entry.relation());
                    var table = metadata.inspect(c, entry.name());
                    if (!table.readOnlyReason().isEmpty())
                        throw Problem.invalid(table.readOnlyReason());
                    return format.read(file, table, excelLimit, excelUncompressedBytes).preview();
                }));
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
                () -> uploads.withFile(format, bytes, actor.name(), file ->
                        write(id,
                                c -> {
                                    repo.lockForRead(c, entry.name(), entry.relation());
                                    var table = metadata.inspect(c, entry.name());
                                    if (!table.readOnlyReason().isEmpty())
                                        throw Problem.invalid(table.readOnlyReason());
                                    var parsed = format.read(file, table, excelLimit, excelUncompressedBytes);
                                    if (!parsed.errors().isEmpty())
                                        throw new ExcelRows.Invalid(parsed.errors());
                                    var rows = parsed.rows();
                                    // 등록 요청과 행을 함께 커밋하고 동일한 파일을 같은 요청 ID로 재전송하면 기존 건수를 반환
                                    int claimed;
                                    try { claimed =
                                            crud.statement(
                                                            """
                                                            INSERT INTO {policies}.import_requests(table_id,request_id,fingerprint,row_count)
                                                            VALUES (?,?,?,?)
                                                            """ + (crud.names().mysql() ? "" : " ON CONFLICT DO NOTHING"))
                                                    .params(id, crud.names().uuid(requestId), hash, rows.size())
                                                    .update();
                                    } catch (org.springframework.dao.DuplicateKeyException duplicate) {
                                        if (!crud.names().mysql()) throw duplicate;
                                        claimed = 0;
                                    }
                                    if (claimed == 0) {
                                        return crud.statement(
                                                        "SELECT row_count FROM"
                                                                + " {policies}.import_requests WHERE"
                                                                + " table_id=? AND request_id=? AND"
                                                                + " fingerprint=?")
                                                .params(id, crud.names().uuid(requestId), hash)
                                                .query(Integer.class)
                                                .optional()
                                                .orElseThrow(Problem::conflict);
                                    }
                                    var pk = table.primary().getFirst();
                                    var inserted = repo.insertBatch(c, table, rows);
                                    updates.invalidateDeleted(id, table, inserted);
                                    for (var after : inserted) {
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
                                })));
    }

    private Row row(
            TableInfo t, Map<String, String> values, Access.Actor actor, Access.Policy grants) {
        return row(t, values, actor, grants, revision(t.relation(), values));
    }

    private Row row(TableInfo t, Map<String, String> values, Access.Actor actor, Access.Policy grants,
            String revision) {
        String key = t.primary().size() == 1 ? values.get(t.primary().getFirst().name()) : null;
        boolean editable =
                t.readOnlyReason().isEmpty() && (actor.admin() || grants.permits(t, values));
        return new Row(values, key, revision, editable);
    }
}
