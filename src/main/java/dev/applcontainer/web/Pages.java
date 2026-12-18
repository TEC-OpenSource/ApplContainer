package dev.applcontainer.web;

import dev.applcontainer.authorization.Access;
import dev.applcontainer.database.Dialect;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class Pages {
    private final Access access;
    private final Dialect dialect;

    public Pages(Access access, Dialect dialect) {
        this.access = access;
        this.dialect = dialect;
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

    @GetMapping({"/", "/query", "/crud", "/tables", "/users", "/history"})
    public String page(HttpServletRequest request, Model model) {
        var actor = access.actor();
        if (java.util.Set.of("/users", "/tables", "/history").contains(request.getServletPath()))
            actor.requireAdmin();
        flash(request, model, "eaiMessage");
        model.addAttribute("username", actor.name());
        model.addAttribute("admin", actor.admin());
        model.addAttribute("mainAdmin", actor.mainAdmin());
        model.addAttribute("objectsByDba", dialect.objectsByDba());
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
