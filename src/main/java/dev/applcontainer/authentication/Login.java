package dev.applcontainer.authentication;

import dev.applcontainer.database.Stores.Store;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class Login {
    @Bean
    BCryptPasswordEncoder passwords() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    @Profile("prototype")
    ApplicationRunner bootstrap(Store app, BCryptPasswordEncoder passwords, Environment env) {
        return args -> {
            boolean encrypted = env.getProperty("APPL_ENCRYPTED", Boolean.class, false);
            if (!app.statement("SELECT EXISTS(SELECT 1 FROM {users}.users WHERE main_admin)")
                    .query(Boolean.class)
                    .single()) {
                String password;
                if (env.getProperty("appl.db.existing", Boolean.class, false)) {
                    if (!encrypted || !env.getProperty("APPL_INITIAL_ADMIN", Boolean.class, false)
                            || app.statement("SELECT EXISTS(SELECT 1 FROM {users}.users)")
                                    .query(Boolean.class).single())
                        throw new IllegalStateException("Check existing database and main administrator");
                    password = java.nio.file.Files.readString(
                            java.nio.file.Path.of("/run/appl-private/config/ADMIN_PASSWORD"));
                } else {
                    password = encrypted
                            ? env.getRequiredProperty("ADMIN_PASSWORD")
                            : env.getProperty("ADMIN_PASSWORD", "admin");
                }
                app.statement(
                                "INSERT INTO {users}.users(username,password_hash,role,main_admin)"
                                        + " VALUES (?,?,'ADMIN',true)" + (app.names().mysql() ? "" : " ON CONFLICT DO NOTHING"))
                        .params(
                                env.getProperty("ADMIN_USERNAME", "admin"),
                                passwords.encode(password))
                        .update();
                if (!app.statement("SELECT EXISTS(SELECT 1 FROM {users}.users WHERE main_admin)")
                        .query(Boolean.class)
                        .single())
                    throw new IllegalStateException("Check initial administrator username");
            }
            if (encrypted)
                java.nio.file.Files.deleteIfExists(
                        java.nio.file.Path.of("/run/appl-private/config/ADMIN_PASSWORD"));
        };
    }

    private boolean admin(dev.applcontainer.authorization.Access access) {
        try {
            return access.actor().admin();
        } catch (dev.applcontainer.web.Problem denied) {
            return false;
        }
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, dev.applcontainer.authorization.Access access,
            EaiAuthentication provider, EaiClient client)
            throws Exception {
        return http.authenticationManager(new org.springframework.security.authentication.ProviderManager(provider))
                .authorizeHttpRequests(
                        auth ->
                                auth.requestMatchers(
                                                "/login",
                                                "/favicon.ico",
                                                "/js/error.js",
                                                "/css/**",
                                                "/actuator/health",
                                                "/actuator/health/readiness",
                                                "/error")
                                        .permitAll()
                                        .requestMatchers("/tables", "/users", "/history", "/api/admin/**")
                                        .access(
                                                (session, context) ->
                                                        new org.springframework.security
                                                                .authorization
                                                                .AuthorizationDecision(
                                                                session.get().isAuthenticated()
                                                                        && admin(access)))
                                        .anyRequest()
                                        .authenticated())
                .formLogin(
                        form ->
                                form.loginPage("/login")
                                        .successHandler(
                                                (req, res, a) -> {
                                                    if (a.getPrincipal() instanceof EaiAuthentication.Employee employee) {
                                                        var session = req.getSession();
                                                        session.setAttribute("eaiLogout", new EaiAuthentication.Logout(client, employee));
                                                        try { access.actor(); }
                                                        catch (dev.applcontainer.web.Problem denied) {
                                                            session.invalidate();
                                                            org.springframework.security.core.context.SecurityContextHolder.clearContext();
                                                            res.sendRedirect(req.getContextPath() + "/login?error");
                                                            return;
                                                        }
                                                        session.setAttribute("eaiMessage", employee.message());
                                                    } else access.actor();
                                                    dev.applcontainer.audit.EventContext.event(
                                                            "LOGIN", "SUCCESS", 0, 0);
                                                    res.sendRedirect(req.getContextPath() + "/");
                                                })
                                        .failureHandler(
                                                (req, res, e) -> {
                                                    dev.applcontainer.audit.EventContext.event(
                                                            "LOGIN", "FAILURE", 0, 0);
                                                    if (e instanceof org.springframework.security.authentication.BadCredentialsException
                                                            || e.getClass() == org.springframework.security.authentication.AuthenticationServiceException.class)
                                                        req.getSession().setAttribute("loginMessage", e.getMessage());
                                                    res.sendRedirect(req.getContextPath() + "/login?error");
                                                })
                                        .permitAll())
                .logout(logout -> logout.logoutSuccessUrl("/login?logout"))
                .exceptionHandling(
                        errors ->
                                errors.authenticationEntryPoint((req, res, ex) -> {
                                    String path = req.getServletPath();
                                    if (path.equals("/api") || path.startsWith("/api/")) {
                                        res.sendError(401);
                                    } else if ("GET".equals(req.getMethod()) && !dev.applcontainer.web.Pages.isPage(path)) {
                                        res.sendError(404);
                                    } else {
                                        res.sendRedirect(req.getContextPath() + "/login");
                                    }
                                }))
                .build();
    }
}
