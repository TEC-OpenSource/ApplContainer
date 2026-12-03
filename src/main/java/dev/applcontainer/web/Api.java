package dev.applcontainer.web;

import dev.applcontainer.authorization.*;
import dev.applcontainer.data.*;
import dev.applcontainer.schema.SchemaService;
import dev.applcontainer.sql.QueryService;
import dev.applcontainer.table.TableService;

import org.springframework.http.HttpStatus;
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

    public Api(
            UserService users,
            TableService tables,
            DataService data,
            SchemaService schemas,
            QueryService query,
            PermissionService permissions) {
        this.users = users;
        this.tables = tables;
        this.data = data;
        this.schemas = schemas;
        this.query = query;
        this.permissions = permissions;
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

    @PostMapping("/tables/{id}/rows")
    Records.Row insert(@PathVariable long id, @RequestBody Records.Change change) {
        return data.change(id, "INSERT", change);
    }

    @PatchMapping("/tables/{id}/rows")
    Records.Row update(@PathVariable long id, @RequestBody Records.Change change) {
        return data.change(id, "UPDATE", change);
    }

    @DeleteMapping("/tables/{id}/rows")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable long id, @RequestBody Records.Change change) {
        data.change(id, "DELETE", change);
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

    @GetMapping("/admin/users")
    List<UserService.Account> users() {
        return users.list();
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
