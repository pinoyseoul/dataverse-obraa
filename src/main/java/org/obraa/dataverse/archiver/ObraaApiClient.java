package org.obraa.dataverse.archiver;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Zero-dependency HTTP client for the OBRAA Partner API (dx.obraa.org).
 *
 * Uses Java's built-in java.net.http.HttpClient with bounded retries for
 * HTTP 429 (respecting Retry-After) and transient 5xx/network failures, plus
 * automatic single retry without sha256 on 409 IMMUTABLE_INITIAL_FINGERPRINT.
 */
public class ObraaApiClient {

    private static final Logger logger = Logger.getLogger(ObraaApiClient.class.getName());
    private static final String USER_AGENT = "dataverse-obraa/1.0.0";
    private static final int MAX_ATTEMPTS = 3; // 1 initial + 2 retries
    private static final long MAX_RETRY_AFTER_MS = 10_000L;

    private final ObraaConfig config;
    private final HttpClient httpClient;

    public ObraaApiClient(ObraaConfig config) {
        this.config = config;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(config.getTimeoutMs()))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public record ApiResult(int statusCode, String body) {
        public boolean isSuccess() {
            return statusCode >= 200 && statusCode < 300;
        }
    }

    /**
     * Verifies the configured Partner Bearer token via GET /api/partner/whoami.
     */
    public ApiResult verifyConnection() throws IOException, InterruptedException {
        return sendWithRetry("GET", config.getApiUrl() + "/api/partner/whoami", null);
    }

    /**
     * Upserts a PID metadata record via POST /api/link/upsert.
     * Automatically retries once without sha256 if OBRAA returns 409 IMMUTABLE_INITIAL_FINGERPRINT.
     */
    public ApiResult upsertRecord(Map<String, Object> payload, boolean dryRun) throws IOException, InterruptedException {
        String endpoint = config.getApiUrl() + "/api/link/upsert" + (dryRun ? "?dryRun=true" : "");
        String jsonBody = toJsonObject(payload);
        ApiResult result = sendWithRetry("POST", endpoint, jsonBody);

        if (result.statusCode() == 409
                && result.body() != null
                && result.body().contains("IMMUTABLE_INITIAL_FINGERPRINT")
                && payload.containsKey("sha256")) {
            logger.info("OBRAA initial fingerprint already sealed for PID; retrying upsert without sha256.");
            Map<String, Object> retryPayload = new LinkedHashMap<>(payload);
            retryPayload.remove("sha256");
            result = sendWithRetry("POST", endpoint, toJsonObject(retryPayload));
        }

        if (result.statusCode() == 409
                && result.body() != null
                && result.body().contains("DUPLICATE_FINGERPRINT")) {
            logger.info("OBRAA file fingerprint already sealed under an existing canonical ARK; treating as already preserved.");
            return new ApiResult(200, result.body());
        }

        return result;
    }

    /**
     * Queries an existing PID record via GET /api/link/query?pid=...
     */
    public ApiResult queryRecord(String pid) throws IOException, InterruptedException {
        String encoded = URLEncoder.encode(pid, StandardCharsets.UTF_8);
        return sendWithRetry("GET", config.getApiUrl() + "/api/link/query?pid=" + encoded, null);
    }

    /**
     * Lists partner-owned PIDs via GET /api/link/list.
     */
    public ApiResult listRecords(int limit, String cursor) throws IOException, InterruptedException {
        StringBuilder url = new StringBuilder(config.getApiUrl())
                .append("/api/link/list?limit=")
                .append(Math.max(1, Math.min(100, limit)));
        if (cursor != null && !cursor.isBlank()) {
            url.append("&cursor=").append(URLEncoder.encode(cursor, StandardCharsets.UTF_8));
        }
        return sendWithRetry("GET", url.toString(), null);
    }

    /**
     * Permanently tombstones a withdrawn/deaccessioned PID via POST /api/link/tombstone.
     */
    public ApiResult tombstoneRecord(String pid, String reason) throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pid", pid);
        body.put("reason", (reason == null || reason.isBlank())
                ? "Deaccessioned by Dataverse repository administrator."
                : reason.trim());
        return sendWithRetry("POST", config.getApiUrl() + "/api/link/tombstone", toJsonObject(body));
    }

    private ApiResult sendWithRetry(String method, String url, String jsonBody)
            throws IOException, InterruptedException {
        IOException lastIoError = null;
        ApiResult lastResult = null;

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofMillis(config.getTimeoutMs()))
                    .header("Authorization", "Bearer " + config.getApiToken())
                    .header("Accept", "application/json")
                    .header("User-Agent", USER_AGENT);

            if ("POST".equalsIgnoreCase(method)) {
                reqBuilder.header("Content-Type", "application/json; charset=utf-8")
                        .POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "{}" : jsonBody, StandardCharsets.UTF_8));
            } else {
                reqBuilder.GET();
            }

            try {
                HttpResponse<String> response = httpClient.send(
                        reqBuilder.build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
                );
                lastResult = new ApiResult(response.statusCode(), response.body());

                if (response.statusCode() != 429 && response.statusCode() < 500) {
                    return lastResult;
                }

                if (attempt < MAX_ATTEMPTS) {
                    long backoffMs = computeBackoffMs(response, attempt);
                    logger.log(Level.WARNING,
                            "OBRAA API returned HTTP {0} on attempt {1}/{2} (token {3}); retrying in {4} ms.",
                            new Object[]{response.statusCode(), attempt, MAX_ATTEMPTS, config.getMaskedToken(), backoffMs});
                    Thread.sleep(backoffMs);
                }
            } catch (IOException e) {
                lastIoError = e;
                if (attempt < MAX_ATTEMPTS) {
                    long backoffMs = 500L * attempt;
                    logger.log(Level.WARNING,
                            "OBRAA API network error on attempt {0}/{1} (token {2}): {3}; retrying in {4} ms.",
                            new Object[]{attempt, MAX_ATTEMPTS, config.getMaskedToken(), e.getMessage(), backoffMs});
                    Thread.sleep(backoffMs);
                }
            }
        }

        if (lastResult != null) {
            return lastResult;
        }
        throw lastIoError != null ? lastIoError : new IOException("OBRAA API request failed without response");
    }

    private static long computeBackoffMs(HttpResponse<?> response, int attempt) {
        if (response.statusCode() == 429) {
            Optional<String> retryAfter = response.headers().firstValue("Retry-After");
            if (retryAfter.isPresent()) {
                try {
                    long seconds = Long.parseLong(retryAfter.get().trim());
                    return Math.max(200L, Math.min(MAX_RETRY_AFTER_MS, seconds * 1000L));
                } catch (NumberFormatException ignored) {
                    // Fall through to exponential backoff
                }
            }
        }
        return Math.min(MAX_RETRY_AFTER_MS, 500L * (1L << (attempt - 1)));
    }

    /**
     * Minimal zero-dependency JSON serializer for flat/nested maps, collections, strings, numbers, and booleans.
     */
    public static String toJsonObject(Map<String, ?> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, ?> entry : map.entrySet()) {
            if (entry.getValue() == null) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            appendJsonString(sb, entry.getKey());
            sb.append(':');
            appendJsonValue(sb, entry.getValue());
        }
        sb.append('}');
        return sb.toString();
    }

    private static void appendJsonValue(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            appendJsonString(sb, s);
        } else if (value instanceof Boolean || value instanceof Number) {
            sb.append(value);
        } else if (value instanceof Collection<?> col) {
            sb.append('[');
            boolean first = true;
            for (Object item : col) {
                if (item == null) {
                    continue;
                }
                if (!first) {
                    sb.append(',');
                }
                first = false;
                appendJsonValue(sb, item);
            }
            sb.append(']');
        } else if (value instanceof Map<?, ?> nested) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : nested.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                if (!first) {
                    sb.append(',');
                }
                first = false;
                appendJsonString(sb, entry.getKey().toString());
                sb.append(':');
                appendJsonValue(sb, entry.getValue());
            }
            sb.append('}');
        } else {
            appendJsonString(sb, value.toString());
        }
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
