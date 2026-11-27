package dev.applcontainer.authentication;

import dev.applcontainer.database.Stores.Store;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class Login {
    @Bean
    BCryptPasswordEncoder passwords() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService users(Store meta) {
        return name ->
                meta.statement(
                                "SELECT username,password_hash,role FROM {users}.users WHERE"
                                        + " username=? AND active")
                        .param(name)
                        .query(
                                (r, i) ->
                                        User.withUsername(r.getString(1))
                                                .password(r.getString(2))
                                                .roles(r.getString(3))
                                                .build())
                        .optional()
                        .orElseThrow(() -> new UsernameNotFoundException("Unknown account"));
    }

    @Bean
    @Profile("prototype")
    ApplicationRunner bootstrap(Store meta, BCryptPasswordEncoder passwords, Environment env) {
        return args -> {
            boolean encrypted = env.getProperty("APPL_ENCRYPTED", Boolean.class, false);
            if (!meta.statement("SELECT EXISTS(SELECT 1 FROM {users}.users WHERE main_admin)")
                    .query(Boolean.class)
                    .single()) {
                String password =
                        encrypted
                                ? env.getRequiredProperty("ADMIN_PASSWORD")
                                : env.getProperty("ADMIN_PASSWORD", "admin");
                meta.statement(
                                "INSERT INTO {users}.users(username,password_hash,role,main_admin)"
                                        + " VALUES (?,?,'ADMIN',true) ON CONFLICT DO NOTHING")
                        .params(
                                env.getProperty("ADMIN_USERNAME", "admin"),
                                passwords.encode(password))
                        .update();
                if (!meta.statement("SELECT EXISTS(SELECT 1 FROM {users}.users WHERE main_admin)")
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
    SecurityFilterChain security(HttpSecurity http, dev.applcontainer.authorization.Access access)
            throws Exception {
        return http.authorizeHttpRequests(
                        auth ->
                                auth.requestMatchers(
                                                "/login",
                                                "/css/**",
                                                "/actuator/health",
                                                "/actuator/health/readiness",
                                                "/error")
                                        .permitAll()
                                        .requestMatchers("/tables", "/users", "/api/admin/**")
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
                                                    access.actor();
                                                    dev.applcontainer.audit.EventContext.event(
                                                            "LOGIN", "SUCCESS", 0, 0);
                                                    res.sendRedirect(req.getContextPath() + "/");
                                                })
                                        .failureHandler(
                                                (req, res, e) -> {
                                                    dev.applcontainer.audit.EventContext.event(
                                                            "LOGIN", "FAILURE", 0, 0);
                                                    res.sendRedirect(
                                                            req.getContextPath() + "/login?error");
                                                })
                                        .permitAll())
                .logout(logout -> logout.logoutSuccessUrl("/login?logout"))
                .exceptionHandling(
                        errors ->
                                errors.defaultAuthenticationEntryPointFor(
                                        (req, res, ex) -> res.sendError(401),
                                        req -> req.getRequestURI().startsWith("/api/")))
                .build();
    }
}
