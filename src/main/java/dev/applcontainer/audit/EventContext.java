package dev.applcontainer.audit;

import dev.applcontainer.authorization.Access.Actor;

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
    private static final ThreadLocal<UUID> REQUEST = new ThreadLocal<>();
    private static final ThreadLocal<Actor> ACTOR = new ThreadLocal<>();

    public static UUID id() {
        return REQUEST.get();
    }

    public static String role() {
        return ACTOR.get() == null ? null : ACTOR.get().admin() ? "ADMIN" : "USER";
    }

    public static void actor(Actor actor) {
        if (id() != null) ACTOR.set(actor);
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
        REQUEST.set(UUID.randomUUID());
        res.setHeader("X-Request-ID", id().toString());
        try {
            chain.doFilter(req, res);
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
}
