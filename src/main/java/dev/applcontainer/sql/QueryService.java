package dev.applcontainer.sql;

import dev.applcontainer.audit.EventContext;
import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.*;
import dev.applcontainer.database.Stores.Store;
import dev.applcontainer.metadata.*;
import dev.applcontainer.web.Problem;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.Semaphore;

@Service
@org.springframework.transaction.annotation.Transactional("policyTransactions")
public class QueryService {
    public record Column(String name, String type) {}

    public record Result(
            List<Column> columns, List<List<String>> rows, long elapsedMs, boolean limited) {}

    private final Store app, reader;
    private final Access access;
    private final MetadataRepository metadata;
    private final Dialect dialect;
    private final Semaphore permits;
    private final int timeout, limit;

    public QueryService(
            Store app,
            Store reader,
            Access access,
            MetadataRepository metadata,
            Dialect dialect,
            @Value("${app.query-timeout}") int timeout,
            @Value("${app.query-limit}") int limit,
            @Value("${app.query-concurrency}") int concurrency) {
        this.app = app;
        this.reader = reader;
        this.access = access;
        this.metadata = metadata;
        this.dialect = dialect;
        if (timeout < 1 || limit < 1 || limit == Integer.MAX_VALUE || concurrency < 1)
            throw new IllegalArgumentException("Query limits");
        this.timeout = timeout;
        this.limit = limit;
        this.permits = new Semaphore(concurrency);
    }

    public Result run(String sql) {
        if (!permits.tryAcquire())
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "실행 중인 쿼리가 많습니다. 잠시 후 다시 시도하세요.");
        long start = System.nanoTime();
        try {
            EventContext.stage("QUERY_ACCESS");
            var actor = access.actor();
            return app.tx()
                    .execute(
                            status -> {
                                var entries = new HashMap<String, Access.Entry>();
                                access.entries(actor)
                                        .forEach(entry -> entries.put(entry.name(), entry));
                                return reader.transaction(
                                        c -> {
                                            EventContext.stage("QUERY_READ_ONLY");
                                            dialect.readOnly(c, timeout);
                                            var touched = new HashMap<String, TableInfo>();
                                            EventContext.stage("QUERY_VALIDATION");
                                            // 결과가 없는 JOIN도 모든 테이블의 조회 권한을 확인하고 검증한 구문만 실행
                                            var query =
                                                    new SelectParser(
                                                                    sql,
                                                                    dialect,
                                                                    name ->
                                                                            touched.computeIfAbsent(
                                                                                    name,
                                                                                    n ->
                                                                                            resolve(
                                                                                                    actor,
                                                                                                    entries
                                                                                                            .get(
                                                                                                                    n))))
                                                            .parse();
                                            EventContext.stage("QUERY_EXECUTE");
                                            var result = execute(c, query, start);
                                            dev.applcontainer.audit.EventContext.event(
                                                    "QUERY",
                                                    "SUCCESS",
                                                    result.rows().size(),
                                                    result.elapsedMs());
                                            return result;
                                        });
                            });
        } finally {
            permits.release();
        }
    }

    private TableInfo resolve(Access.Actor actor, Access.Entry entry) {
        if (entry == null) throw Problem.denied();
        EventContext.stage("QUERY_ACCESS");
        access.entry(actor, entry.id(), false);
        EventContext.stage("QUERY_METADATA");
        // Jdbc uses the current read-only connection, including during metadata discovery.
        var resolved = Jdbc.connection(
                reader.pool(),
                c -> {
                    try (var s = c.createStatement()) {
                        s.executeQuery("SELECT * FROM " + dialect.rows(entry.name()) + " WHERE 1=0")
                                .close();
                    }
                    var table = metadata.inspect(c, entry.name());
                    if (table.relation() != entry.relation()) throw Problem.conflict();
                    return table;
                });
        EventContext.stage("QUERY_VALIDATION");
        return resolved;
    }

    private Result execute(java.sql.Connection c, SelectParser.Query query, long start)
            throws java.sql.SQLException {
        try (var statement = c.prepareStatement(query.sql())) {
            statement.setQueryTimeout(timeout);
            statement.setMaxRows(limit + 1);
            statement.setFetchSize(Math.min(limit + 1, 256));
            for (int i = 0; i < query.parameters().size(); i++)
                statement.setObject(i + 1, query.parameters().get(i));
            try (var result = statement.executeQuery()) {
                var columns = new ArrayList<Column>();
                var md = result.getMetaData();
                // A database may omit invisible columns from a wildcard selection.
                boolean aligned = query.labels().size() == md.getColumnCount();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    var type = Values.type(md.getColumnType(i), md.getColumnTypeName(i));
                    String label = aligned ? query.labels().get(i - 1) : null;
                    columns.add(new Column(label == null ? md.getColumnLabel(i) : label, type.name()));
                }
                var rows = new ArrayList<List<String>>();
                while (rows.size() < limit && result.next()) {
                    var row = new ArrayList<String>();
                    for (int i = 1; i <= columns.size(); i++) row.add(Values.read(result, i));
                    rows.add(row);
                }
                boolean limited = rows.size() == limit && result.next();
                return new Result(columns, rows, (System.nanoTime() - start) / 1_000_000, limited);
            }
        }
    }
}
