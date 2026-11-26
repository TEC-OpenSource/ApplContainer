package dev.applcontainer.web;

import dev.applcontainer.authorization.Access;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class Pages {
    private final Access access;

    public Pages(Access access) {
        this.access = access;
    }

    @GetMapping("/login")
    public String login() {
        return "login";
    }

    @GetMapping({"/", "/query", "/crud", "/tables"})
    public String page(HttpServletRequest request, Model model) {
        var actor = access.actor();
        model.addAttribute("username", actor.name());
        model.addAttribute("admin", actor.admin());
        model.addAttribute(
                "page",
                switch (request.getServletPath()) {
                    case "/query" -> "query";
                    case "/crud" -> "crud";
                    case "/tables" -> "tables";
                    default -> "explorer";
                });
        return "index";
    }
}
