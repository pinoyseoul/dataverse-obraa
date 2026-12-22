package org.obraa.dataverse.archiver;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ObraaApiClientTest {

    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private ObraaConfig testConfig() {
        return new ObraaConfig(baseUrl, "ob_partner_testtoken_9876", true, "none", 3000, false, "", "");
    }

    @Test
    void verifyConnectionSendsBearerHeader() throws Exception {
        List<String> authHeaders = new ArrayList<>();
        server.createContext("/api/partner/whoami", exchange -> {
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            writeJson(exchange, 200, "{\"ok\":true,\"partnerId\":\"p_test\"}");
        });
        server.start();

        ObraaApiClient client = new ObraaApiClient(testConfig());
        ObraaApiClient.ApiResult result = client.verifyConnection();

        assertEquals(200, result.statusCode());
        assertTrue(result.isSuccess());
        assertEquals(List.of("Bearer ob_partner_testtoken_9876"), authHeaders);
    }

    @Test
    void upsertRetriesOnceWithoutSha256OnImmutableFingerprint409() throws Exception {
        List<String> receivedBodies = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();

        server.createContext("/api/link/upsert", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            receivedBodies.add(body);
            if (calls.incrementAndGet() == 1) {
                writeJson(exchange, 409, "{\"code\":\"IMMUTABLE_INITIAL_FINGERPRINT\"}");
            } else {
                writeJson(exchange, 200, "{\"status\":\"updated\"}");
            }
        });
        server.start();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("pid", "10.7910/DVN/TEST");
        payload.put("url", "https://dataverse.example.edu/dataset.xhtml?persistentId=doi%3A10.7910%2FDVN%2FTEST");
        payload.put("title", "Coastal Survey");
        payload.put("creators", List.of("Maria Santos"));
        payload.put("sha256", "a".repeat(64));

        ObraaApiClient client = new ObraaApiClient(testConfig());
        ObraaApiClient.ApiResult result = client.upsertRecord(payload, false);

        assertEquals(200, result.statusCode());
        assertEquals(2, receivedBodies.size());
        assertTrue(receivedBodies.get(0).contains("\"sha256\""));
        assertFalse(receivedBodies.get(1).contains("\"sha256\""));
    }

    @Test
    void upsertRetriesOnTransient500And429() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/api/link/upsert", exchange -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                exchange.getResponseHeaders().add("Retry-After", "1");
                writeJson(exchange, 429, "{\"code\":\"RATE_LIMITED\"}");
            } else if (n == 2) {
                writeJson(exchange, 503, "{\"error\":\"temporary\"}");
            } else {
                writeJson(exchange, 201, "{\"status\":\"created\"}");
            }
        });
        server.start();

        Map<String, Object> payload = Map.of(
                "pid", "ark:14373/d1abc",
                "url", "https://openscience.ph/dataset.xhtml?persistentId=ark%3A14373%2Fd1abc"
        );

        ObraaApiClient client = new ObraaApiClient(testConfig());
        ObraaApiClient.ApiResult result = client.upsertRecord(payload, false);

        assertEquals(201, result.statusCode());
        assertEquals(3, calls.get());
    }

    @Test
    void tombstoneSendsPidAndReason() throws Exception {
        List<String> bodies = new ArrayList<>();
        server.createContext("/api/link/tombstone", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            writeJson(exchange, 200, "{\"success\":true,\"status\":\"tombstoned\"}");
        });
        server.start();

        ObraaApiClient client = new ObraaApiClient(testConfig());
        ObraaApiClient.ApiResult result = client.tombstoneRecord("10.7910/DVN/OLD", "Deaccessioned by admin.");

        assertEquals(200, result.statusCode());
        assertEquals(1, bodies.size());
        assertTrue(bodies.get(0).contains("\"pid\":\"10.7910/DVN/OLD\""));
        assertTrue(bodies.get(0).contains("\"reason\":\"Deaccessioned by admin.\""));
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
