package org.obraa.dataverse.archiver;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Standalone admin CLI bundled inside dataverse-obraa.jar.
 *
 * Usage:
 *   java -jar dataverse-obraa-1.0.0.jar --check
 *   java -jar dataverse-obraa-1.0.0.jar --tombstone <pid> --reason "<reason>"
 *   java -jar dataverse-obraa-1.0.0.jar --reconcile-deaccessions --dataverse-url https://repo.example.edu [--dataverse-token <key>] [--dry-run]
 *   java -jar dataverse-obraa-1.0.0.jar --backfill --dataverse-url https://repo.example.edu --dataverse-token <admin-key> [--delay-ms 600] [--limit 100]
 */
public class ObraaReconcileCli {

    private static final Pattern PID_PATTERN = Pattern.compile("\"pid\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern SLUG_PATTERN = Pattern.compile("\"slug\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern RECORD_OBJECT_PATTERN = Pattern.compile("\\{[^{}]*\"(?:pid|slug)\"\\s*:\\s*\"[^\"]+\"[^{}]*\\}");
    private static final Pattern WITHDRAWN_STATUS_PATTERN = Pattern.compile("\"status\"\\s*:\\s*\"(?:withdrawn|tombstoned)\"");
    private static final Pattern CURSOR_PATTERN = Pattern.compile("\"cursor\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern GLOBAL_ID_PATTERN = Pattern.compile("\"global_id\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern VERSION_STATE_PATTERN = Pattern.compile("\"versionState\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern DATASET_ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");
    private static final Pattern MAJOR_VER_PATTERN = Pattern.compile("\"versionNumber\"\\s*:\\s*(\\d+)");
    private static final Pattern MINOR_VER_PATTERN = Pattern.compile("\"versionMinorNumber\"\\s*:\\s*(\\d+)");

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || hasFlag(args, "--help") || hasFlag(args, "-h")) {
            printUsage();
            return;
        }

        ObraaConfig config = ObraaConfig.fromEnvironment();
        if (!config.isEnabled()) {
            System.err.println("ERROR: OBRAA API token is not set. Set dataverse_archiver_obraa_api__token or OBRAA_API_TOKEN.");
            System.exit(1);
        }

        ObraaApiClient client = new ObraaApiClient(config);

        if (hasFlag(args, "--check")) {
            ObraaApiClient.ApiResult res = client.verifyConnection();
            System.out.println("OBRAA API URL : " + config.getApiUrl());
            System.out.println("Partner Token : " + config.getMaskedToken());
            System.out.println("HTTP Status   : " + res.statusCode());
            System.out.println("Response      : " + res.body());
            System.exit(res.isSuccess() ? 0 : 2);
            return;
        }

        if (hasFlag(args, "--tombstone")) {
            String pid = getOption(args, "--tombstone");
            String reason = getOption(args, "--reason");
            if (pid == null || pid.isBlank()) {
                System.err.println("ERROR: --tombstone requires a PID value.");
                System.exit(1);
            }
            ObraaApiClient.ApiResult res = client.tombstoneRecord(pid, reason);
            System.out.println("HTTP Status: " + res.statusCode());
            System.out.println("Response   : " + res.body());
            System.exit(res.isSuccess() ? 0 : 2);
            return;
        }

        if (hasFlag(args, "--reconcile-deaccessions")) {
            String dvUrl = trimTrailingSlash(getOption(args, "--dataverse-url"));
            String dvToken = getOption(args, "--dataverse-token");
            boolean dryRun = hasFlag(args, "--dry-run");
            if (dvUrl == null || dvUrl.isBlank()) {
                System.err.println("ERROR: --reconcile-deaccessions requires --dataverse-url <url>.");
                System.exit(1);
            }
            reconcileDeaccessions(client, dvUrl, dvToken, dryRun);
            return;
        }

        if (hasFlag(args, "--backfill")) {
            String dvUrl = trimTrailingSlash(getOption(args, "--dataverse-url"));
            String dvToken = getOption(args, "--dataverse-token");
            long delayMs = parseLongOption(args, "--delay-ms", 600L);
            int limit = (int) parseLongOption(args, "--limit", 100L);
            if (dvUrl == null || dvUrl.isBlank() || dvToken == null || dvToken.isBlank()) {
                System.err.println("ERROR: --backfill requires --dataverse-url <url> and --dataverse-token <admin-key>.");
                System.exit(1);
            }
            backfillPublishedDatasets(dvUrl, dvToken, delayMs, limit);
            return;
        }

        printUsage();
        System.exit(1);
    }

    /**
     * Checks partner-owned PIDs in OBRAA against Dataverse and tombstones datasets
     * whose versions are all DEACCESSIONED (bridging Dataverse's lack of a PostDeaccession workflow).
     */
    static int reconcileDeaccessions(ObraaApiClient client, String dvUrl, String dvToken, boolean dryRun)
            throws Exception {
        HttpClient dvHttp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        String cursor = null;
        int checked = 0;
        int tombstoned = 0;

        while (true) {
            ObraaApiClient.ApiResult page = client.listRecords(50, cursor);
            if (!page.isSuccess()) {
                System.err.println("Failed to list OBRAA records: HTTP " + page.statusCode());
                break;
            }
            List<String> slugs = extractActivePids(page.body());
            if (slugs.isEmpty()) {
                break;
            }

            for (String slug : slugs) {
                checked++;
                String dvPid = toDataversePersistentId(slug);
                String checkUrl = dvUrl + "/api/datasets/:persistentId/?persistentId="
                        + URLEncoder.encode(dvPid, StandardCharsets.UTF_8);

                HttpRequest.Builder req = HttpRequest.newBuilder()
                        .uri(URI.create(checkUrl))
                        .timeout(Duration.ofSeconds(10))
                        .GET();
                if (dvToken != null && !dvToken.isBlank()) {
                    req.header("X-Dataverse-key", dvToken);
                }

                HttpResponse<String> dvRes = dvHttp.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (dvRes.statusCode() == 200 && isDeaccessionedResponse(dvRes.body())) {
                    if (dryRun) {
                        System.out.println("[DRY-RUN] Would tombstone deaccessioned PID: " + slug);
                    } else {
                        ObraaApiClient.ApiResult tr = client.tombstoneRecord(
                                slug, "Dataset deaccessioned in Harvard Dataverse."
                        );
                        System.out.println("Tombstoned " + slug + " -> HTTP " + tr.statusCode());
                        if (tr.isSuccess()) {
                            tombstoned++;
                        }
                    }
                }
            }

            String nextCursor = extractFirst(CURSOR_PATTERN, page.body());
            if (nextCursor == null || nextCursor.equals(cursor)) {
                break;
            }
            cursor = nextCursor;
        }

        System.out.println("Deaccession reconciliation complete. Checked=" + checked + ", Tombstoned=" + tombstoned);
        return tombstoned;
    }

    /**
     * Triggers Dataverse's native admin archive endpoint for published datasets with rate-limit-safe pacing.
     */
    private static void backfillPublishedDatasets(String dvUrl, String dvToken, long delayMs, int limit)
            throws Exception {
        HttpClient dvHttp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        int start = 0;
        int perPage = Math.min(50, Math.max(1, limit));
        int processed = 0;

        while (processed < limit) {
            String searchUrl = dvUrl + "/api/search?q=*&type=dataset&start=" + start + "&per_page=" + perPage;
            HttpRequest searchReq = HttpRequest.newBuilder()
                    .uri(URI.create(searchUrl))
                    .timeout(Duration.ofSeconds(15))
                    .header("X-Dataverse-key", dvToken)
                    .GET()
                    .build();
            HttpResponse<String> searchRes = dvHttp.send(searchReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (searchRes.statusCode() != 200) {
                System.err.println("Dataverse search failed: HTTP " + searchRes.statusCode());
                break;
            }

            List<String> globalIds = extractAll(GLOBAL_ID_PATTERN, searchRes.body());
            if (globalIds.isEmpty()) {
                break;
            }

            for (String gid : globalIds) {
                if (processed >= limit) {
                    break;
                }
                String dsUrl = dvUrl + "/api/datasets/:persistentId/?persistentId="
                        + URLEncoder.encode(gid, StandardCharsets.UTF_8);
                HttpResponse<String> dsRes = dvHttp.send(
                        HttpRequest.newBuilder().uri(URI.create(dsUrl)).header("X-Dataverse-key", dvToken).GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
                );
                if (dsRes.statusCode() == 200) {
                    String dsId = extractFirst(DATASET_ID_PATTERN, dsRes.body());
                    String major = extractFirst(MAJOR_VER_PATTERN, dsRes.body());
                    String minor = extractFirst(MINOR_VER_PATTERN, dsRes.body());
                    if (dsId != null && major != null && minor != null) {
                        String archiveUrl = dvUrl + "/api/admin/submitDatasetVersionToArchive/"
                                + dsId + "/" + major + "." + minor;
                        HttpResponse<String> archRes = dvHttp.send(
                                HttpRequest.newBuilder()
                                        .uri(URI.create(archiveUrl))
                                        .header("X-Dataverse-key", dvToken)
                                        .POST(HttpRequest.BodyPublishers.noBody())
                                        .build(),
                                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
                        );
                        System.out.println("Backfill " + gid + " (v" + major + "." + minor + ") -> HTTP " + archRes.statusCode());
                        processed++;
                        if (delayMs > 0) {
                            Thread.sleep(delayMs);
                        }
                    }
                }
            }
            start += globalIds.size();
        }
        System.out.println("Backfill complete. Processed=" + processed);
    }

    static List<String> extractActivePids(String listJsonBody) {
        List<String> active = new ArrayList<>();
        if (listJsonBody == null || listJsonBody.isBlank()) {
            return active;
        }
        Matcher objMatcher = RECORD_OBJECT_PATTERN.matcher(listJsonBody);
        while (objMatcher.find()) {
            String obj = objMatcher.group();
            if (WITHDRAWN_STATUS_PATTERN.matcher(obj).find()) {
                continue;
            }
            String pid = extractFirst(PID_PATTERN, obj);
            if (pid == null) {
                pid = extractFirst(SLUG_PATTERN, obj);
            }
            if (pid != null && !pid.isBlank()) {
                active.add(pid);
            }
        }
        return active;
    }

    static boolean isDeaccessionedResponse(String jsonBody) {
        if (jsonBody == null || jsonBody.isBlank()) {
            return false;
        }
        List<String> states = extractAll(VERSION_STATE_PATTERN, jsonBody);
        return !states.isEmpty() && states.stream().allMatch("DEACCESSIONED"::equals);
    }

    static String toDataversePersistentId(String obraaPid) {
        if (obraaPid == null) {
            return "";
        }
        String trimmed = obraaPid.trim();
        if (trimmed.startsWith("10.")) {
            return "doi:" + trimmed;
        }
        return trimmed;
    }

    private static List<String> extractAll(Pattern pattern, String input) {
        List<String> matches = new ArrayList<>();
        if (input == null) {
            return matches;
        }
        Matcher m = pattern.matcher(input);
        while (m.find()) {
            matches.add(m.group(1));
        }
        return matches;
    }

    private static String extractFirst(Pattern pattern, String input) {
        if (input == null) {
            return null;
        }
        Matcher m = pattern.matcher(input);
        return m.find() ? m.group(1) : null;
    }

    private static boolean hasFlag(String[] args, String flag) {
        for (String arg : args) {
            if (flag.equals(arg)) {
                return true;
            }
        }
        return false;
    }

    private static String getOption(String[] args, String name) {
        for (int i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i])) {
                return args[i + 1];
            }
        }
        return null;
    }

    private static long parseLongOption(String[] args, String name, long defaultValue) {
        String raw = getOption(args, name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static String trimTrailingSlash(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static void printUsage() {
        System.out.println("dataverse-obraa CLI");
        System.out.println("  --check");
        System.out.println("  --tombstone <pid> --reason \"<reason>\"");
        System.out.println("  --reconcile-deaccessions --dataverse-url <url> [--dataverse-token <key>] [--dry-run]");
        System.out.println("  --backfill --dataverse-url <url> --dataverse-token <admin-key> [--delay-ms 600] [--limit 100]");
    }
}
