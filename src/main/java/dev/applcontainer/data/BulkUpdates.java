package dev.applcontainer.data;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.sql.MutationParser.Mutation;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.sql.*;
import java.util.*;

@Service
public class BulkUpdates {
    public record Preview(String keyColumn, Map<String, String> values, int count,
            List<Map<String, String>> rows, UUID confirmation, Records.BulkUndo undo) {}

    private final Store crud;
    private final DataRepository repo;
    private final UpdateUndoRepository updates;
    private final Audit audit;
    private final ObjectMapper json;

    public BulkUpdates(Store crud, DataRepository repo, Audit audit, ObjectMapper json, UpdateUndoRepository updates) {
        this.crud = crud;
        this.repo = repo;
        this.audit = audit;
        this.json = json;
        this.updates = updates;
    }

    Preview run(Connection c, Access.Actor actor, Access.Entry entry, TableInfo table, Access.Policy grants,
            Mutation command, String sql, int limit, UUID confirmation) throws SQLException {
        String pk = table.primary().getFirst().name();
        var rows = repo.matching(c, table, table.column(command.conditionColumn()), command.conditionValue(),
                limit, confirmation != null);
        for (var row : rows)
            if (!actor.admin() && !grants.permits(table, row)) throw Problem.denied();

        // Hash the ordered full row snapshots, target and exact SQL. Only the proof lives in the DB.
        String proof = Records.digest(json.writeValueAsBytes(List.of(entry.version(), table.relation(), sql, rows)));
        if (confirmation == null) {
            UUID token = rows.isEmpty() ? null : UUID.randomUUID();
            if (token != null) remember(actor.id(), entry.id(), token, proof);
            var preview = rows.stream().map(row -> {
                Map<String, String> fields = new LinkedHashMap<>();
                fields.put(pk, row.get(pk));
                command.values().keySet().forEach(name -> fields.put(name, row.get(name)));
                return fields;
            }).toList();
            return new Preview(pk, command.values(), rows.size(), preview, token, null);
        }

        int consumed = crud.statement("DELETE FROM {logs}.bulk_update_previews WHERE actor_id=? AND table_id=?"
                        + " AND confirmation=? AND fingerprint=?")
                .params(actor.id(), entry.id(), crud.names().uuid(confirmation), proof).update();
        if (consumed != 1 || rows.isEmpty())
            throw new Problem(org.springframework.http.HttpStatus.CONFLICT,
                    "미리보기의 대상이나 값이 달라졌거나 이미 사용했습니다. 변경 내용을 다시 확인하세요.");

        updates.clearExtraRows(actor.id(), entry.id());
        var receipts = new ArrayList<Records.Undo>(rows.size());
        for (var before : rows) {
            String key = before.get(pk);
            var after = repo.write(c, table, key, command.values(), false);
            if (!actor.admin() && !grants.permits(table, after)) throw Problem.denied();
            var previous = new LinkedHashMap<String, String>();
            for (var column : table.columns()) {
                String name = column.name();
                if (column.editable() && (command.values().containsKey(name) || !Objects.equals(before.get(name), after.get(name))))
                    previous.put(name, before.get(name));
            }
            var inverse = new Records.Change(entry.version(), key, Records.revision(table.relation(), after), previous);
            var receipt = new Records.Undo(confirmation, updates.rowDigest(before), inverse);
            updates.remember(c, table, actor.id(), entry.id(), receipt, receipts.size(), rows.size());
            receipts.add(receipt);
            audit.group(crud, actor.id(), entry.id(), audit.rowKey(pk, key), "BULK_UPDATE_ROW",
                    before, after, confirmation);
        }
        audit.group(crud, actor.id(), entry.id(), null, "BULK_UPDATE", null,
                Map.of("count", rows.size()), confirmation);
        return new Preview(pk, command.values(), rows.size(), List.of(), null,
                new Records.BulkUndo(entry.version(), confirmation, receipts));
    }

    private void remember(long actor, long table, UUID token, String proof) {
        String upsert = crud.names().mysql() ? " ON DUPLICATE KEY UPDATE "
                : " ON CONFLICT (actor_id,table_id) DO UPDATE SET ";
        crud.statement("INSERT INTO {logs}.bulk_update_previews(actor_id,table_id,confirmation,fingerprint)"
                        + " VALUES (:actor,:table,:token,:proof)" + upsert + "confirmation=:token,fingerprint=:proof")
                .param("actor", actor).param("table", table)
                .param("token", crud.names().uuid(token)).param("proof", proof).update();
    }
}
