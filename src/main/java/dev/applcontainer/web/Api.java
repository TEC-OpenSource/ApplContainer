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

    private final TableService tables;
    private final DataService data;
    private final SchemaService schemas;
    private final QueryService query;
    private final PermissionService permissions;

    public Api(
            TableService tables,
            DataService data,
            SchemaService schemas,
            QueryService query,
            PermissionService permissions) {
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
}
