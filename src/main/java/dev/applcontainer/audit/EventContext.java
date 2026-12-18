package dev.applcontainer.audit;

import dev.applcontainer.authorization.Access.Actor;
import dev.applcontainer.database.SchemaNames;

import jakarta.servlet.*;
import jakarta.servlet.http.*;

import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class EventContext extends OncePerRequestFilter {
    private static final class Request {
        final UUID id = UUID.randomUUID();
        final long start = System.nanoTime();
        final String database;
        String stage;
        Throwable reported;
        FailureDetail detail;

        Request(String database) {
            this.database = database;
        }
    }

    private final String database;

    public EventContext(SchemaNames names) {
        database = names.mysql() ? "MySQL" : "PostgreSQL";
    }

    private static final ThreadLocal<Request> REQUEST = new ThreadLocal<>();
    private static final ThreadLocal<Actor> ACTOR = new ThreadLocal<>();

    public static UUID id() {
        return REQUEST.get() == null ? null : REQUEST.get().id;
    }

    public static String role() {
        return ACTOR.get() == null ? null : ACTOR.get().admin() ? "ADMIN" : "USER";
    }

    public static void actor(Actor actor) {
        if (id() != null) ACTOR.set(actor);
    }

    public static void stage(String name) {
        if (REQUEST.get() != null) REQUEST.get().stage = name;
    }

    public static String stage() {
        return REQUEST.get() == null ? null : REQUEST.get().stage;
    }

    public static FailureDetail reported(Throwable error) {
        var request = REQUEST.get();
        return request != null && request.reported == error ? request.detail : null;
    }

    public static FailureDetail failure(Throwable error, String operation, Long tableId, String target) {
        var request = REQUEST.get();
        var previous = reported(error);
        if (previous != null) return previous;
        String stage = stage() == null ? operation : stage();
        String database = request == null ? null : request.database;
        var detail = FailureDetail.describe(error, stage, database,
                request == null ? 0 : (System.nanoTime() - request.start) / 1_000_000);
        if (request != null) {
            request.reported = error;
            request.detail = detail;
        }
        logFailure(error, detail, stage.startsWith("QUERY_") ? "QUERY" : operation, tableId, target, id());
        return detail;
    }

    public static void logFailure(Throwable error, FailureDetail detail, String operation,
            Long tableId, String target, UUID requestId) {
        // Driver messages and full stack traces may contain SQL, parameters or connection strings.
        String source = "-";
        Throwable cause = error;
        for (int i = 0; i < 24 && cause != null; i++, cause = cause.getCause()) {
            for (var frame : cause.getStackTrace()) {
                if (frame.getClassName().startsWith("dev.applcontainer.")
                        && !frame.getClassName().equals("dev.applcontainer.web.Problem")
                        && !frame.getClassName().equals("dev.applcontainer.sql.Tokens")) {
                    source = frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber();
                    break;
                }
            }
        }
        LoggerFactory.getLogger("operations").warn(
                "event=DATABASE request={} actor={} role={} operation={} tableId={} target={} result=FAILURE"
                        + " stage={} database={} code={} sqlState={} vendorCode={} exception={} source={}"
                        + " elapsedMs={} reason={} hint={}",
                requestId, ACTOR.get() == null ? null : ACTOR.get().id(), role(), operation, tableId,
                target == null ? null : target.replaceAll("[\\p{Cntrl}\\s]", "_"), detail.stage(),
                detail.database(), detail.code(), detail.sqlState(), detail.vendorCode(),
                error.getClass().getSimpleName(), source, detail.elapsedMs(), detail.message(), detail.hint());
    }

    public static void event(String name, String result, long count, long millis) {
        LoggerFactory.getLogger("operations")
                .info(
                        "event={} request={} actor={} role={} result={} count={} elapsedMs={}",
                        name,
                        id(),
                        ACTOR.get() == null ? null : ACTOR.get().id(),
                        role(),
                        result,
                        count,
                        millis);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        REQUEST.set(new Request(database));
        // The servlet error dispatch runs after this filter clears its thread-local state.
        req.setAttribute("appl.requestId", id());
        res.setHeader("X-Request-ID", id().toString());
        try {
            chain.doFilter(req, res);
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException error) {
            // The login success handler checks permissions after Spring has saved the session.
            if ("POST".equals(req.getMethod()) && "/login".equals(req.getServletPath())) {
                var session = req.getSession(false);
                if (session != null) session.invalidate();
            }
            unavailable(req, res, error);
        } finally {
            if (res.getStatus() >= 400)
                event(
                        req.getServletPath().equals("/api/query")
                                ? "QUERY"
                                : req.getMethod()
                                        + " "
                                        + java.util.Objects.toString(
                                                req.getAttribute(
                                                        org.springframework.web.servlet
                                                                .HandlerMapping
                                                                .BEST_MATCHING_PATTERN_ATTRIBUTE),
                                                "REQUEST"),
                        Integer.toString(res.getStatus()),
                        0,
                        (System.nanoTime() - start) / 1_000_000);
            REQUEST.remove();
            ACTOR.remove();
        }
    }

    public static void unavailable(HttpServletRequest req, HttpServletResponse res, Exception error)
            throws IOException {
        failure(error, "REQUEST", null, null);
        if (error instanceof dev.applcontainer.database.Stores.MissingInitialData)
            req.setAttribute("appl.missingInitialData", true);
        if (!res.isCommitted()) res.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
    }
}
