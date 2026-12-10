package dev.applcontainer.authentication;

import com.sun.net.httpserver.*;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.*;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@TestConfiguration
public class EaiFixture {
    private HttpsServer server;
    private final Map<String,AtomicInteger> logouts = new ConcurrentHashMap<>();

    private final Map<String,CountDownLatch> pendingReplies = new ConcurrentHashMap<>();

    public CountDownLatch holdLogoutReply(String name) {
        var release = new CountDownLatch(1);
        pendingReplies.put(name.toUpperCase(Locale.ROOT),release);
        return release;
    }

    @Bean(destroyMethod="stop")
    EaiFixtureServer fixtureServer() throws Exception {
        return new EaiFixtureServer();
    }

    public class EaiFixtureServer {
        final SSLContext tls;
        EaiFixtureServer() throws Exception {
            var path = Files.createTempDirectory("im-eai-tls").resolve("test.p12");
            char[] password = "fixture-only".toCharArray();
            var store = KeyStore.getInstance("PKCS12");
            try {
                var keytool = Path.of(System.getProperty("java.home"),"bin","keytool").toString();
                var process = new ProcessBuilder(keytool,"-genkeypair","-alias","test","-keyalg","EC","-dname","CN=localhost",
                        "-ext","SAN=IP:127.0.0.1","-validity","1","-storetype","PKCS12","-keystore",path.toString(),
                        "-storepass","fixture-only").redirectErrorStream(true).start();
                if (process.waitFor()!=0) throw new IllegalStateException("Test TLS setup");
                try (var in = Files.newInputStream(path)) { store.load(in,password); }
            } finally {
                Files.deleteIfExists(path); Files.deleteIfExists(path.getParent());
            }
            var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store,password);
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            tls = SSLContext.getInstance("TLS");
            tls.init(keys.getKeyManagers(),trust.getTrustManagers(),null);
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.setHttpsConfigurator(new HttpsConfigurator(tls));
            server.createContext("/", EaiFixture.this::respond);
            server.start();
        }
        public void stop() { server.stop(0); }
    }

    @Bean @Primary
    EaiClient fixtureClient(ObjectMapper json,EaiFixtureServer fixture) {
        return new EaiClient(json,HttpClient.newBuilder().sslContext(fixture.tls).build());
    }

    public String url() { return "https://127.0.0.1:"+server.getAddress().getPort()+"/"; }
    public int logouts(String name) { return logouts.getOrDefault(name.toUpperCase(Locale.ROOT),new AtomicInteger()).get(); }

    private void respond(HttpExchange exchange) throws java.io.IOException {
        try (exchange) {
            var body = new ObjectMapper().readTree(exchange.getRequestBody());
            var headers = exchange.getRequestHeaders();
            String name = body.path("userID").asString();
            boolean header = name.equals(headers.getFirst("user-id")) && name.equals(name.toUpperCase(Locale.ROOT))
                    && body.path("clientIp").asString().equals(headers.getFirst("X-Forwarded-For"))
                    && headers.getFirst("global-id").matches("[a-f0-9]{32}") && body.path("systemId").asString().equals("test");
            boolean ok = false;
            if (header && "login".equals(headers.getFirst("interface-id"))) {
                try {
                    var expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest("FIXTURE".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    ok = expected.equals(body.path("password").asString());
                } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
            }
            if (header && "logout".equals(headers.getFirst("interface-id")) && !body.has("password")) {
                logouts.computeIfAbsent(name,k -> new AtomicInteger()).incrementAndGet();
                var release = pendingReplies.remove(name);
                try {
                    ok = release == null || release.await(30,TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] result = (ok ? "{\"returnType\":\"OK\",\"returnMsg\":\"accepted\"}"
                    : "{\"returnType\":\"FA\",\"returnMsg\":\"rejected\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,result.length);
            exchange.getResponseBody().write(result);
        }
    }
}
