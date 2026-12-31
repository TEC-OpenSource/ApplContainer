package dev.applcontainer.web;

import dev.applcontainer.audit.HistoryService;
import dev.applcontainer.authorization.*;
import dev.applcontainer.data.*;
import dev.applcontainer.schema.SchemaService;
import dev.applcontainer.schema.MysqlSchemaChanges;
import dev.applcontainer.sql.QueryService;
import dev.applcontainer.table.TableService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api")
public class Api {
    public record Sql(String sql) {}

    public record Name(String name) {}

    private final UserService users;
    private final TableService tables;
    private final DataService data;
    private final SchemaService schemas;
    private final QueryService query;
    private final PermissionService permissions;
    private final HistoryService history;
    private final MysqlSchemaChanges changes;

    public Api(
            UserService users,
            TableService tables,
            DataService data,
            SchemaService schemas,
            QueryService query,
            PermissionService permissions,
            MysqlSchemaChanges changes,
            HistoryService history) {
        this.changes = changes;
        this.users = users;
        this.tables = tables;
        this.data = data;
        this.schemas = schemas;
        this.query = query;
        this.permissions = permissions;
        this.history = history;
    }

    @GetMapping("/tables")
    List<Access.Entry> tables() {
        return tables.list();
    }

    @GetMapping("/tables/{id}")
    TableService.Details table(@PathVariable long id) {
        return tables.detail(id);
    }

    @GetMapping("/tables/{id}/rows")
    Records.Page rows(
            @PathVariable long id,
            @RequestParam(required = false) Integer limit,
            @RequestParam(defaultValue = "0") int offset) {
        return data.page(id, limit, offset);
    }

    @GetMapping("/tables/{id}/grid")
    DataService.Grid grid(
            @PathVariable long id,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(required = false) String snapshot,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return data.grid(id, offset, snapshot, refresh);
    }

    @PostMapping("/tables/{id}/rows/sql/preview")
    DataService.MutationPreview previewSql(@PathVariable long id, @RequestBody DataService.SqlInput input) {
        return data.previewSql(id, input);
    }

    @PostMapping("/tables/{id}/rows/sql/apply")
    DataService.AppliedBulk applyBulk(@PathVariable long id, @RequestBody DataService.BulkApply input) {
        return data.applyBulk(id, input);
    }

    @PostMapping("/tables/{id}/rows/sql/undo")
    Map<String, Integer> undoBulk(@PathVariable long id, @RequestBody Records.BulkUndo receipt) {
        return Map.of("count", data.undoBulk(id, receipt));
    }

    @PostMapping("/tables/{id}/rows")
    Records.Row insert(@PathVariable long id, @RequestBody Records.Change change) {
        return data.change(id, "INSERT", change);
    }

    @PatchMapping("/tables/{id}/rows")
    Records.Row update(@PathVariable long id, @RequestBody Records.Change change,
            @RequestParam(defaultValue = "false") boolean undoable) {
        return undoable ? data.editorUpdate(id, change) : data.change(id, "UPDATE", change);
    }

    @PostMapping("/tables/{id}/rows/undo")
    Records.Row undo(@PathVariable long id, @RequestBody Records.Undo undo) {
        return data.undo(id, undo);
    }

    @DeleteMapping("/tables/{id}/rows")
    ResponseEntity<?> delete(@PathVariable long id, @RequestBody Records.Change change,
            @RequestParam(defaultValue = "false") boolean undoable) {
        if (undoable) return ResponseEntity.ok(data.editorDelete(id, change));
        data.change(id, "DELETE", change);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/tables/{id}/rows/delete/undo")
    DataService.Restored undoDelete(@PathVariable long id, @RequestBody Records.BulkUndo receipt) {
        return data.undoDelete(id, receipt);
    }

    @PostMapping("/admin/tables/{id}/excel/preview")
    ExcelRows.Preview previewExcel(
            @PathVariable long id,
            @RequestParam long version,
            @RequestParam org.springframework.web.multipart.MultipartFile file)
            throws java.io.IOException {
        var format = UploadFormat.fromFilename(file.getOriginalFilename());
        return data.previewFile(id, version, format, file.getBytes());
    }

    @PostMapping("/admin/tables/{id}/excel")
    Map<String, Integer> excel(
            @PathVariable long id,
            @RequestParam long version,
            @RequestParam UUID requestId,
            @RequestParam org.springframework.web.multipart.MultipartFile file)
            throws java.io.IOException {
        var format = UploadFormat.fromFilename(file.getOriginalFilename());
        return Map.of("count", data.importFile(id, version, requestId, format, file.getBytes()));
    }

    @PostMapping("/query")
    QueryService.Result query(@RequestBody Sql sql) {
        return query.run(sql.sql());
    }

    @GetMapping("/admin/history/recovery")
    List<MysqlSchemaChanges.Recovery> recovery() {
        return changes.outstanding();
    }

    @PostMapping("/admin/history/recovery/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void recover(@PathVariable UUID id) {
        changes.recover(id);
    }

    @GetMapping("/admin/history")
    HistoryService.Page history(
            @RequestParam(required = false) Long beforeId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "") String operation,
            @RequestParam(defaultValue = "") String result,
            @RequestParam(defaultValue = "") String table,
            @RequestParam(defaultValue = "false") boolean partialTable,
            @RequestParam(defaultValue = "") String requestId,
            @RequestParam(required = false) Long tableId,
            @RequestParam(required = false) UUID operationId) {
        return history.list(beforeId, limit, operation, result, table, partialTable, requestId.strip(), tableId, operationId);
    }

    @GetMapping("/admin/history/tables")
    List<String> historyTables() {
        return history.tableNames();
    }

    @GetMapping("/admin/history/{id}")
    HistoryService.Detail historyDetail(@PathVariable long id) {
        return history.detail(id);
    }

    @GetMapping("/admin/tables")
    List<TableService.Details> inventory() {
        return tables.inventory();
    }

    @PostMapping("/admin/tables")
    Map<String, Long> create(@RequestBody Sql sql) {
        return Map.of("id", schemas.create(sql.sql()));
    }

    @PostMapping("/admin/register")
    Map<String, Long> register(@RequestBody Name name) {
        return Map.of("id", schemas.register(name.name()));
    }

    @GetMapping("/admin/tables/{id}/permissions")
    PermissionService.Permissions grants(@PathVariable long id) {
        return permissions.permissions(id);
    }

    @PutMapping("/admin/tables/{id}/permissions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void grant(@PathVariable long id, @RequestBody PermissionService.Grant grant) {
        permissions.change(id, grant);
    }

    @PostMapping("/admin/tables/{id}/alter/preview")
    SchemaService.Preview preview(
            @PathVariable long id, @RequestBody SchemaService.AlterRequest request) {
        return schemas.alter(id, request, false);
    }

    @PostMapping("/admin/tables/{id}/alter")
    SchemaService.Preview alter(
            @PathVariable long id, @RequestBody SchemaService.AlterRequest request) {
        return schemas.alter(id, request, true);
    }

    @PostMapping("/admin/tables/{id}/drop/preview")
    SchemaService.DropPreview previewDrop(@PathVariable long id) {
        return schemas.previewDrop(id);
    }

    @PostMapping("/admin/tables/{id}/drop")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void drop(@PathVariable long id, @RequestBody SchemaService.DropRequest request) {
        schemas.drop(id, request);
    }

    @GetMapping("/admin/users")
    List<UserService.Account> users() {
        return users.list();
    }

    @GetMapping("/admin/user-attribute-columns")
    List<String> attributeColumns() {
        return users.columns();
    }

    @PutMapping("/admin/user-attribute-columns")
    void attributeColumns(@RequestBody UserService.ColumnUpdate body) {
        users.changeColumns(body);
    }

    @PutMapping("/admin/users/{id}")
    void user(@PathVariable long id, @RequestBody UserService.Update body) {
        users.change(id, body);
    }

    public record Toggle(boolean enabled) {}

    @PutMapping("/admin/tables/{id}/visibility")
    void visibility(@PathVariable long id, @RequestBody Toggle body) {
        permissions.visibility(id, body.enabled());
    }

    @PutMapping("/admin/tables/{id}/edit-mode")
    void editMode(@PathVariable long id, @RequestBody PermissionService.ModeChange body) {
        permissions.editMode(id, body);
    }

    @PutMapping("/admin/tables/{id}/row-grants")
    void assignRow(@PathVariable long id, @RequestBody PermissionService.RowChange body) {
        permissions.assignRow(id, body, false);
    }

    @DeleteMapping("/admin/tables/{id}/row-grants")
    void revokeRow(@PathVariable long id, @RequestBody PermissionService.RowChange body) {
        permissions.assignRow(id, body, true);
    }

    @PutMapping("/admin/tables/{id}/mappings")
    void mapping(@PathVariable long id, @RequestBody Access.Mapping body) {
        permissions.mapping(id, body, false);
    }

    @DeleteMapping("/admin/tables/{id}/mappings")
    void removeMapping(@PathVariable long id, @RequestBody Access.Mapping body) {
        permissions.mapping(id, body, true);
    }
}
