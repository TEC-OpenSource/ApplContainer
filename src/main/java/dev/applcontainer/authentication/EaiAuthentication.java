package dev.applcontainer.authentication;

import dev.applcontainer.audit.EventContext;
import dev.applcontainer.database.Stores.Store;
import jakarta.servlet.http.*;
import org.springframework.security.authentication.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import org.springframework.stereotype.Component;

import java.security.Principal;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class EaiAuthentication implements AuthenticationProvider {
    public record Employee(String name, long generation, EaiSettings.Config config, String ip, String message)
            implements Principal {
        public String getName() { return name; }
    }

    static class Logout implements HttpSessionBindingListener {
        private final EaiClient client;
        private final Employee employee;
        private final AtomicBoolean closed = new AtomicBoolean();

        Logout(EaiClient client, Employee employee) {
            this.client = client;
            this.employee = employee;
        }

        @Override
        public void valueUnbound(HttpSessionBindingEvent event) {
            if (closed.compareAndSet(false,true)) client.logout(employee.config(),employee.name(),employee.ip());
        }
    }

    private record Account(String name, String hash, String role, boolean main, boolean eligible, long generation) {}
    private final Store app;
    private final BCryptPasswordEncoder passwords;
    private final EaiClient client;
    private final EaiSettings settings;

    public EaiAuthentication(Store app, BCryptPasswordEncoder passwords, EaiClient client, EaiSettings settings) {
        this.app = app;
        this.passwords = passwords;
        this.client = client;
        this.settings = settings;
    }

    private BadCredentialsException denied() {
        return new BadCredentialsException("아이디 또는 비밀번호를 확인하세요.");
    }

    @Override
    public Authentication authenticate(Authentication request) {
        if (!(request.getCredentials() instanceof String password) || password.isEmpty()) throw denied();
        EventContext.stage("LOGIN_ACCOUNT");
        var account = app.statement("SELECT username,password_hash,role,main_admin,im_managed AND im_employed,im_generation"
                        + " FROM {users}.users WHERE username=? AND active").param(request.getName())
                .query((r,i) -> new Account(r.getString(1),r.getString(2),r.getString(3),r.getBoolean(4),r.getBoolean(5),r.getLong(6)))
                .optional().orElseThrow(this::denied);
        Object principal = account.name();
        if (account.main()) {
            if (!passwords.matches(password, account.hash())) throw denied();
        } else {
            EventContext.stage("LOGIN_SETTINGS");
            var config = settings.current();
            if (!config.enabled() || !account.eligible()) throw denied();
            String ip = clientIp(request);
            String message = client.login(config, account.name(), ip, password);
            principal = new Employee(account.name(), account.generation(), config, ip, message);
        }
        return UsernamePasswordAuthenticationToken.authenticated(principal, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + account.role())));
    }

    static String clientIp(Authentication request) {
        if (request.getDetails() instanceof WebAuthenticationDetails web) {
            String ip = web.getRemoteAddress();
            if (ip != null && !ip.isBlank()) return ip;
        }
        return "0.0.0.0";
    }

    @Override
    public boolean supports(Class<?> type) {
        return UsernamePasswordAuthenticationToken.class.isAssignableFrom(type);
    }
}
