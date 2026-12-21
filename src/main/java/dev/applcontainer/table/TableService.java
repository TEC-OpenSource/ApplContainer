package dev.applcontainer.table;

import dev.applcontainer.authorization.Access;
import dev.applcontainer.authorization.Access.Entry;
import dev.applcontainer.metadata.*;
import dev.applcontainer.web.Problem;

import org.springframework.stereotype.Service;

import java.util.*;

@Service
@org.springframework.transaction.annotation.Transactional("policyTransactions")
public class TableService {
    public record Details(
            Long id,
            TableInfo metadata,
            String readOnlyReason,
            long version,
            List<String> protectedColumns) {}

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
        var actor = access.actor();
        var entry = access.entry(actor, id, false);
        var t = checked(entry);
        return new Details(
                id,
                t,
                t.readOnlyReason(),
                entry.version(),
                actor.admin()
                        ? List.of()
                        : access.mappings(id).stream().map(Access.Mapping::column).toList());
    }

    public List<Entry> list() {
        var visible = access.entries(access.actor());
        var actual = metadata.relations(visible.stream().map(Entry::name).toList());
        return visible.stream()
                .filter(e -> Objects.equals(actual.get(e.name()), e.relation()))
                .toList();
    }

    public List<Details> inventory() {
        var actor = access.actor();
        actor.requireAdmin();
        var registered = new HashMap<String, Entry>();
        access.entries(actor).forEach(e -> registered.put(e.name(), e));
        var pending = access.pendingTables();
        return metadata.names().stream()
                .filter(name -> !pending.contains(name))
                .sorted()
                .map(
                        name -> {
                            var table = metadata.inspect(name);
                            var e = registered.get(name);
                            return new Details(
                                    e != null && e.relation() == table.relation() ? e.id() : null,
                                    table,
                                    table.readOnlyReason(),
                                    e == null ? 0 : e.version(),
                                    List.of());
                        })
                .toList();
    }
}
