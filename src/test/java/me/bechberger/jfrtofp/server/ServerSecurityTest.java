package me.bechberger.jfrtofp.server;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import me.bechberger.jfrtofp.processor.Config;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class ServerSecurityTest {

    private static Server server;
    private static int port;
    private static Path secret;
    private static final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll
    static void start() throws Exception {
        System.clearProperty(Server.HOST_PROPERTY);
        secret = Files.createTempFile("secret", ".json.gz");
        Files.writeString(secret, "secret");
        server = new Server(-1, -1, new Config(), false);
        var t = new Thread(server);
        t.setDaemon(true);
        t.start();
        for (int i = 0; i < 100; i++) {
            try {
                port = server.getPort();
                break;
            } catch (NullPointerException e) {
                Thread.sleep(100);
            }
        }
        assertTrue(port > 0);
    }

    @AfterAll
    static void stop() throws Exception {
        Files.deleteIfExists(secret);
    }

    private HttpResponse<String> get(String rawPath, String origin) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + rawPath));
        if (origin != null) {
            b.header("Origin", origin);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void bindsToLoopbackByDefault() throws Exception {
        assertEquals("127.0.0.1", System.getProperty(Server.HOST_PROPERTY, Server.DEFAULT_HOST));
        try (var s = new Socket("127.0.0.1", port)) {
            assertTrue(s.isConnected());
        }
        // a non-loopback address of this machine must not accept connections
        for (var ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
            for (var a : java.util.Collections.list(ni.getInetAddresses())) {
                if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                    assertThrows(java.io.IOException.class, () -> {
                        try (var s = new Socket()) {
                            s.connect(new java.net.InetSocketAddress(a, port), 1000);
                        }
                    });
                }
            }
        }
    }

    @Test
    void corsOnlyForOwnOrigin() throws Exception {
        var ok = get("/files/nonexistent.json.gz", "http://localhost:" + port);
        var evil = get("/files/nonexistent.json.gz", "http://evil.example.com");
        assertEquals("http://localhost:" + port,
                ok.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertNull(evil.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertNotEquals("*", ok.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
    }

    @Test
    void traversalIsRejected() throws Exception {
        var name = secret.getFileName().toString().replace(".json.gz", "");
        var rel = secret.getParent().toString() + "/" + name;
        String[] attempts = {
                "/files/..%2F" + name + ".json.gz",
                "/files/%2e%2e%2f" + name + ".json.gz",
                "/files/%252e%252e%252f" + name + ".json.gz",
                "/files/..%5C" + name + ".json.gz",
                "/files/" + rel.replace("/", "%2F") + ".json.gz",
                "/files/%2Fetc%2Fpasswd.json.gz",
                "/files/..%2F..%2F..%2Fetc%2Fpasswd.json.gz",
                "/files/..%00.json.gz",
        };
        for (var a : attempts) {
            var r = get(a, null);
            assertNotEquals("secret", r.body(), a);
            assertTrue(r.statusCode() == 404 || r.statusCode() == 400, a + " -> " + r.statusCode());
        }
    }

    @Test
    void resolveHelper() {
        assertNull(Server.resolveInServedDirectory("../x.json.gz"));
        assertNull(Server.resolveInServedDirectory("/etc/passwd"));
        assertNull(Server.resolveInServedDirectory("a/b.json.gz"));
        assertNull(Server.resolveInServedDirectory("a\\b.json.gz"));
        assertNull(Server.resolveInServedDirectory("a\0b"));
        assertNotNull(Server.resolveInServedDirectory("fine.json.gz"));
    }

    @Test
    void hostOptionIsHonoured() throws Exception {
        var s = new Server("127.0.0.2", -1, -1, new Config(), null, null, false);
        assertTrue(s.allowedOrigins().stream().anyMatch(o -> o.startsWith("http://127.0.0.2:")));
    }
}
