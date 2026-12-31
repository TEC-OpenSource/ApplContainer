package dev.applcontainer.data;

import dev.applcontainer.database.Dialect;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.TableInfo;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Repository;

import tools.jackson.databind.ObjectMapper;

import java.sql.*;
import java.util.*;

@Repository
public class UpdateUndoRepository {
    private final Store crud;
    private final Dialect dialect;
    private final ObjectMapper json;

    public UpdateUndoRepository(Store crud, Dialect dialect, ObjectMapper json) {
        this.crud = crud;
        this.dialect = dialect;
        this.json = json;
    }

    // Only a fingerprint is persisted. Prior values stay in the editor's receipt, including NULLs.
    private String fingerprint(Records.Undo undo) {
        var change = undo.change();
        return Records.digest(json.writeValueAsBytes(List.of(undo.operationId(), undo.beforeRevision(),
                change.version(), change.key(), change.revision(), new TreeMap<>(change.values()))));
    }

    String rowDigest(Map<String, String> values) {
        return Records.digest(json.writeValueAsBytes(new TreeMap<>(values)));
    }

    private String stamp(Connection c, TableInfo table, String key) throws SQLException {
        var pk = table.primary().getFirst();
        String sql = "SELECT " + dialect.undoStamp(pk) + " FROM " + dialect.rows(table.name())
                + " WHERE " + dialect.quote(pk.name()) + "=?";
        try (var p = c.prepareStatement(sql)) {
            p.setObject(1, pk.bind(key));
            try (var r = p.executeQuery()) {
                if (!r.next()) throw Problem.conflict();
                return r.getString(1);
            }
        }
    }

    void clearExtraRows(long actor, long id) {
        crud.statement("DELETE FROM {logs}.update_undo WHERE actor_id=? AND table_id=? AND row_slot>0")
                .params(actor, id).update();
    }

    void clear(long actor, long id) {
        crud.statement("DELETE FROM {logs}.update_undo WHERE actor_id=? AND table_id=?")
                .params(actor, id).update();
    }

    // An absent row has no database stamp. Reserve a non-hex prefix in the existing 64-character field.
    private String deletedStamp(TableInfo table, String key) {
        return "!" + Records.digest(json.writeValueAsBytes(List.of(table.relation(),
                Records.keyPrefix(table.primary().getFirst()), key))).substring(1);
    }

    // Reusing a key invalidates the old deletion for every actor, even if the new row is later removed.
    void invalidateDeleted(long id, TableInfo table, List<Map<String, String>> rows) {
        String pk = table.primary().getFirst().name();
        for (int start = 0; start < rows.size(); start += 256) {
            var stamps = rows.subList(start, Math.min(start + 256, rows.size())).stream()
                    .map(row -> deletedStamp(table, row.get(pk))).toList();
            crud.statement("DELETE FROM {logs}.update_undo WHERE table_id=:id AND row_stamp IN (:stamps)")
                    .param("id", id).param("stamps", stamps).update();
        }
    }

    // Bind each bulk proof to its position and total size. A subset cannot be redeemed.
    private String proof(Records.Undo undo, int slot, int size) {
        if (size == 0) return fingerprint(undo);
        return Records.digest(json.writeValueAsBytes(List.of("bulk", slot, size, fingerprint(undo))));
    }

    void remember(Connection c, TableInfo table, long actor, long id, Records.Undo undo) throws SQLException {
        clearExtraRows(actor, id);
        remember(c, table, actor, id, undo, 0, 0);
    }

    void remember(Connection c, TableInfo table, long actor, long id, Records.Undo undo, int slot, int bulkSize)
            throws SQLException {
        save(actor, id, undo, slot, bulkSize, stamp(c, table, undo.change().key()));
    }

    void rememberDeleted(TableInfo table, long actor, long id, Records.Undo undo, int slot, int count) {
        save(actor, id, undo, slot, count, deletedStamp(table, undo.change().key()));
    }

    private void save(long actor, long id, Records.Undo undo, int slot, int bulkSize, String stamp) {
        String onConflict = dialect.mysql() ? " ON DUPLICATE KEY UPDATE "
                : " ON CONFLICT (actor_id,table_id,row_slot) DO UPDATE SET ";
        crud.statement("INSERT INTO {logs}.update_undo(actor_id,table_id,operation_id,fingerprint,row_stamp,row_slot)"
                        + " VALUES (:actor,:table,:op,:proof,:stamp,:slot)" + onConflict
                        + "operation_id=:op,fingerprint=:proof,row_stamp=:stamp")
                .param("actor", actor).param("table", id).param("op", crud.names().uuid(undo.operationId()))
                .param("slot", slot).param("proof", proof(undo, slot, bulkSize))
                .param("stamp", stamp).update();
    }

    void consume(Connection c, TableInfo table, long actor, long id, Records.Undo undo) throws SQLException {
        consume(c, table, actor, id, undo, 0, 0);
    }

    void consume(Connection c, TableInfo table, long actor, long id, Records.Undo undo, int slot, int bulkSize)
            throws SQLException {
        consume(actor, id, undo, slot, bulkSize, stamp(c, table, undo.change().key()));
    }

    void consumeDeleted(TableInfo table, long actor, long id, Records.Undo undo, int slot, int count) {
        consume(actor, id, undo, slot, count, deletedStamp(table, undo.change().key()));
    }

    private void consume(long actor, long id, Records.Undo undo, int slot, int bulkSize, String stamp) {
        int found = crud.statement("DELETE FROM {logs}.update_undo WHERE actor_id=? AND table_id=?"
                        + " AND row_slot=? AND operation_id=? AND fingerprint=? AND row_stamp=?")
                .params(actor, id, slot, crud.names().uuid(undo.operationId()),
                        proof(undo, slot, bulkSize), stamp).update();
        if (found != 1) throw new Problem.StaleUndo();
    }
}
