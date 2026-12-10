package dev.applcontainer.authentication;

import org.springframework.security.authentication.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;
import java.util.*;

@Component
public class EaiClient {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private final ObjectMapper json;
    private final HttpClient http;

    @org.springframework.beans.factory.annotation.Autowired
    public EaiClient(ObjectMapper json) {
        this(json, HttpClient.newHttpClient());
    }

    EaiClient(ObjectMapper json, HttpClient http) {
        this.json = json;
        this.http = http;
    }

    HttpRequest request(EaiSettings.Config config, String name, String ip, String password) {
        String user = name.toUpperCase(Locale.ROOT);
        var payload = new LinkedHashMap<String,String>();
        payload.put("userID", user);
        payload.put("clientIp", ip);
        payload.put("systemId", config.systemId());
        if (password != null) {
            try {
                byte[] bytes = password.toUpperCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
                payload.put("password", Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(bytes)));
            } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        }
        return HttpRequest.newBuilder(URI.create(config.endpoint())).timeout(REQUEST_TIMEOUT)
                .header("interface-id", password == null ? config.logoutId() : config.loginId())
                .header("global-id", UUID.randomUUID().toString().replace("-", ""))
                .header("user-id", user).header("X-Forwarded-For", ip)
                .header("Content-Type", "application/json; charset=utf-8").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
    }

    String login(EaiSettings.Config config, String name, String ip, String password) {
        try {
            var reply = http.send(request(config,name,ip,password), HttpResponse.BodyHandlers.ofString());
            if (reply.statusCode()/100 != 2) throw unavailable();
            var body = json.readTree(reply.body());
            if (body == null || !body.path("returnType").isString()
                    || body.hasNonNull("returnMsg") && !body.path("returnMsg").isString()) throw unavailable();
            String message = body.path("returnMsg").asString("");
            if (message.length() > 512) message = message.substring(0, 512);
            if (!"OK".equals(body.path("returnType").asString()))
                throw new BadCredentialsException(message.isBlank() ? "EAI 인증이 거절되었습니다." : message);
            return message;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (java.io.IOException | IllegalArgumentException | tools.jackson.core.JacksonException e) {
            throw unavailable();
        }
    }

    private AuthenticationServiceException unavailable() {
        return new AuthenticationServiceException("EAI 서버 응답을 확인할 수 없습니다.");
    }

    void logout(EaiSettings.Config config, String name, String ip) {
        Thread.startVirtualThread(() -> {
            boolean ok = false;
            try {
                var reply = http.send(request(config,name,ip,null), HttpResponse.BodyHandlers.discarding());
                ok = reply.statusCode()/100 == 2;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException | RuntimeException ignored) {
                // The local session is already invalid. Never log the endpoint or the payload.
            } finally {
                dev.applcontainer.audit.EventContext.event("EAI_LOGOUT", ok ? "SUCCESS" : "FAILURE", 0, 0);
            }
        });
    }
}
