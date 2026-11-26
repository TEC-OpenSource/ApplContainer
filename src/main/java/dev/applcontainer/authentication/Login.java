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
                meta.sql()
                        .sql(
                                "SELECT username,password_hash,role FROM app_meta.users WHERE"
                                    + " username=?")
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
        return args ->
                meta.sql()
                        .sql(
                                "INSERT INTO app_meta.users(username,password_hash,role) VALUES"
                                    + " (?,?,'ADMIN') ON CONFLICT (username) DO NOTHING")
                        .params(
                                env.getProperty("ADMIN_USERNAME", "admin"),
                                passwords.encode(env.getProperty("ADMIN_PASSWORD", "admin")))
                        .update();
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(
                        auth ->
                                auth.requestMatchers(
                                                "/login", "/css/**", "/actuator/health", "/error")
                                        .permitAll()
                                        .requestMatchers("/tables", "/api/admin/**")
                                        .hasRole("ADMIN")
                                        .anyRequest()
                                        .authenticated())
                .formLogin(
                        form -> form.loginPage("/login").defaultSuccessUrl("/", true).permitAll())
                .logout(logout -> logout.logoutSuccessUrl("/login?logout"))
                .exceptionHandling(
                        errors ->
                                errors.defaultAuthenticationEntryPointFor(
                                        (req, res, ex) -> res.sendError(401),
                                        req -> req.getRequestURI().startsWith("/api/")))
                .build();
    }
}
