package dev.applcontainer.schema;

import dev.applcontainer.audit.Audit;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.*;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.*;

import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class SchemaService {
    private final Store ddl;
    private final Access access;
    private final MetadataRepository metadata;
    private final Dialect dialect;
    private final Audit audit;

    public SchemaService(
            Store ddl, Access access, MetadataRepository metadata, Dialect dialect, Audit audit) {
        this.ddl = ddl;
        this.access = access;
        this.metadata = metadata;
        this.dialect = dialect;
        this.audit = audit;
    }

    public long create(String sql) {
        access.actor().requireAdmin();
        return create(new CreateParser(sql).parse(dialect.schema()));
    }

    public long create(TableDefinition definition) {
        return apply(definition.name(), dialect.create(definition));
    }

    public long register(String name) {
        return apply(name, null);
    }

    private long apply(String name, String create) {
        var actor = access.actor();
        actor.requireAdmin();
        String operation = create == null ? "REGISTER" : "CREATE_TABLE";
        return audit.attempt(actor.id(), null, name, operation, () -> ddl.transaction(c -> {
            if (create != null) {
                try (var statement = c.createStatement()) { statement.execute(create); }
            } else {
                dialect.lockRegistration(c, name);
            }
            var info = metadata.inspect(c, name);
            dialect.grant(c, name);
            long id = dialect.register(c, info.name(), info.relation());
            if (create != null) audit.record(ddl, actor.id(), id, null, "CREATE_TABLE", null, Map.of("table", name));
            audit.record(ddl, actor.id(), id, null, "REGISTER", null, Map.of("table", name));
            return id;
        }));
    }
}
