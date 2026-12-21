package dev.applcontainer.web;

import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.Dialect;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class Pages {
    private final Access access;
    private final Dialect dialect;
    private final WebAssets assets;

    public Pages(Access access, Dialect dialect, WebAssets assets) {
        this.access = access;
        this.dialect = dialect;
        this.assets = assets;
    }

    @ExceptionHandler({org.springframework.dao.DataAccessException.class,
            org.springframework.transaction.TransactionException.class})
    void unavailable(HttpServletRequest request, HttpServletResponse response, Exception error)
            throws java.io.IOException {
        dev.applcontainer.audit.EventContext.unavailable(request, response, error);
    }

    @ExceptionHandler(Problem.class)
    void denied(HttpServletResponse response, Problem error) throws java.io.IOException {
        response.sendError(error.status.value());
    }

    private void flash(HttpServletRequest request, Model model, String key) {
        var session = request.getSession(false);
        if (session != null) {
            model.addAttribute(key, session.getAttribute(key));
            session.removeAttribute(key);
        }
    }

    @GetMapping("/login")
    public String login(HttpServletRequest request, Model model) {
        flash(request, model, "loginMessage");
        return "login";
    }

    public static boolean isPage(String path) {
        return java.util.Set.of("/", "/query", "/crud", "/tables", "/users", "/history", "/login").contains(path);
    }

    @GetMapping({"/", "/query", "/crud", "/tables", "/users", "/history"})
    public String page(HttpServletRequest request, Model model) {
        var actor = access.actor();
        if (java.util.Set.of("/users", "/tables", "/history").contains(request.getServletPath()))
            actor.requireAdmin();
        flash(request, model, "eaiMessage");
        model.addAttribute("assets", assets.path);
        model.addAttribute("username", actor.name());
        model.addAttribute("admin", actor.admin());
        model.addAttribute("mainAdmin", actor.mainAdmin());
        model.addAttribute("objectsByDba", dialect.objectsByDba());
        model.addAttribute("wasManaged", dialect.wasManaged());
        model.addAttribute(
                "page",
                switch (request.getServletPath()) {
                    case "/query" -> "query";
                    case "/crud" -> "crud";
                    case "/users" -> "users";
                    case "/history" -> "history";
                    case "/tables" -> "tables";
                    default -> "explorer";
                });
        return "index";
    }
}
