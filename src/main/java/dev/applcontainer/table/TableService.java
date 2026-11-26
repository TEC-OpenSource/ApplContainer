package dev.applcontainer.table;

import dev.applcontainer.authorization.Access;
import dev.applcontainer.authorization.Access.Entry;
import dev.applcontainer.metadata.*;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class TableService {
    public record Details(Long id, TableInfo metadata, String readOnlyReason) {}

    private final Access access;
    private final MetadataRepository metadata;

    public TableService(Access access, MetadataRepository metadata) {
        this.access = access;
        this.metadata = metadata;
    }

    public TableInfo checked(Entry e) {
        var t = metadata.inspect(e.name());
        if (e.relation() != t.relation()) throw Problem.conflict();
        return t;
    }

    public Details detail(long id) {
        var t = checked(access.entry(access.actor(), id, false));
        return new Details(id, t, t.readOnlyReason());
    }

    public List<Entry> list() {
        var actual = new HashSet<>(metadata.names());
        return access.entries(access.actor()).stream()
                .filter(e -> actual.contains(e.name()))
                .filter(e -> metadata.inspect(e.name()).relation() == e.relation())
                .toList();
    }

    public List<Details> inventory() {
        var actor = access.actor();
        actor.requireAdmin();
        var registered = new HashMap<String, Entry>();
        access.entries(actor).forEach(e -> registered.put(e.name(), e));
        return metadata.names().stream()
                .sorted()
                .map(
                        name -> {
                            var table = metadata.inspect(name);
                            var e = registered.get(name);
                            return new Details(
                                    e != null && e.relation() == table.relation() ? e.id() : null,
                                    table,
                                    table.readOnlyReason());
                        })
                .toList();
    }
}
