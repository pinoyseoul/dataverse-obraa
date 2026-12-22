package org.obraa.dataverse.archiver;

import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Immutable configuration for the Harvard Dataverse OBRAA Archiver plugin.
 *
 * Follows Dataverse 6.x MicroProfile Config naming conventions:
 *   JVM property: dataverse.archiver.obraa.<option>
 *   Docker env:   dataverse_archiver_obraa_<option> (hyphens mapped to "__")
 *   CLI fallback: OBRAA_<OPTION>
 */
public final class ObraaConfig {

    public static final String DEFAULT_API_URL = "https://dx.obraa.org";
    public static final boolean DEFAULT_TDM_RESERVATION = true;
    public static final String DEFAULT_AI_DISCLOSURE = "none";
    public static final int DEFAULT_TIMEOUT_MS = 6000;
    public static final int MIN_TIMEOUT_MS = 1000;
    public static final int MAX_TIMEOUT_MS = 30000;
    public static final boolean DEFAULT_FAIL_ON_ERROR = false;

    private static final Set<String> VALID_AI_DISCLOSURES = Set.of(
            "none", "editorial_assist", "computational_tool", "synthetic"
    );

    private final String apiUrl;
    private final String apiToken;
    private final boolean tdmReservation;
    private final String aiDisclosure;
    private final int timeoutMs;
    private final boolean failOnError;
    private final String delegateArchiverClass;
    private final String siteUrl;

    public ObraaConfig(
            String apiUrl,
            String apiToken,
            boolean tdmReservation,
            String aiDisclosure,
            int timeoutMs,
            boolean failOnError,
            String delegateArchiverClass,
            String siteUrl
    ) {
        this.apiUrl = trimTrailingSlash(isBlank(apiUrl) ? DEFAULT_API_URL : apiUrl.trim());
        this.apiToken = apiToken == null ? "" : apiToken.trim();
        this.tdmReservation = tdmReservation;
        String normalizedAi = isBlank(aiDisclosure) ? DEFAULT_AI_DISCLOSURE : aiDisclosure.trim().toLowerCase(Locale.ROOT);
        this.aiDisclosure = VALID_AI_DISCLOSURES.contains(normalizedAi) ? normalizedAi : DEFAULT_AI_DISCLOSURE;
        this.timeoutMs = Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, timeoutMs));
        this.failOnError = failOnError;
        this.delegateArchiverClass = delegateArchiverClass == null ? "" : delegateArchiverClass.trim();
        this.siteUrl = siteUrl == null ? "" : trimTrailingSlash(siteUrl.trim());
    }

    /**
     * Loads configuration from JVM system properties and environment variables.
     */
    public static ObraaConfig fromEnvironment() {
        return fromMaps(System.getProperties(), System.getenv());
    }

    /**
     * Loads configuration from explicit property and environment maps (useful for unit tests).
     */
    public static ObraaConfig fromMaps(Map<?, ?> sysProps, Map<String, String> env) {
        String apiUrl = resolve("api-url", "OBRAA_API_URL", DEFAULT_API_URL, sysProps, env);
        String apiToken = resolve("api-token", "OBRAA_API_TOKEN", "", sysProps, env);
        boolean tdmReservation = parseBoolean(
                resolve("tdm-reservation", "OBRAA_TDM_RESERVATION", String.valueOf(DEFAULT_TDM_RESERVATION), sysProps, env),
                DEFAULT_TDM_RESERVATION
        );
        String aiDisclosure = resolve("ai-disclosure", "OBRAA_AI_DISCLOSURE", DEFAULT_AI_DISCLOSURE, sysProps, env);
        int timeoutMs = parseInt(
                resolve("timeout-ms", "OBRAA_TIMEOUT_MS", String.valueOf(DEFAULT_TIMEOUT_MS), sysProps, env),
                DEFAULT_TIMEOUT_MS
        );
        boolean failOnError = parseBoolean(
                resolve("fail-on-error", "OBRAA_FAIL_ON_ERROR", String.valueOf(DEFAULT_FAIL_ON_ERROR), sysProps, env),
                DEFAULT_FAIL_ON_ERROR
        );
        String delegateClass = resolve("delegate-archiver-class", "OBRAA_DELEGATE_ARCHIVER_CLASS", "", sysProps, env);
        String siteUrl = resolve("site-url", "OBRAA_SITE_URL", "", sysProps, env);

        return new ObraaConfig(
                apiUrl, apiToken, tdmReservation, aiDisclosure, timeoutMs, failOnError, delegateClass, siteUrl
        );
    }

    private static String resolve(
            String optionName,
            String legacyEnvName,
            String defaultValue,
            Map<?, ?> sysProps,
            Map<String, String> env
    ) {
        String jvmKey = "dataverse.archiver.obraa." + optionName;
        String mpEnvKey = "dataverse_archiver_obraa_" + optionName.replace("-", "__");
        String mpUpperEnvKey = mpEnvKey.toUpperCase(Locale.ROOT);

        Object propVal = sysProps != null ? sysProps.get(jvmKey) : null;
        if (propVal != null && !propVal.toString().isBlank()) {
            return propVal.toString().trim();
        }
        if (env != null) {
            if (!isBlank(env.get(mpEnvKey))) {
                return env.get(mpEnvKey).trim();
            }
            if (!isBlank(env.get(mpUpperEnvKey))) {
                return env.get(mpUpperEnvKey).trim();
            }
            if (!isBlank(legacyEnvName) && !isBlank(env.get(legacyEnvName))) {
                return env.get(legacyEnvName).trim();
            }
        }
        return defaultValue;
    }

    public String getApiUrl() {
        return apiUrl;
    }

    public String getApiToken() {
        return apiToken;
    }

    public boolean isEnabled() {
        return !isBlank(apiToken);
    }

    public boolean isTdmReservation() {
        return tdmReservation;
    }

    public String getAiDisclosure() {
        return aiDisclosure;
    }

    public int getTimeoutMs() {
        return timeoutMs;
    }

    public boolean isFailOnError() {
        return failOnError;
    }

    public String getDelegateArchiverClass() {
        return delegateArchiverClass;
    }

    public boolean hasDelegateArchiver() {
        return !isBlank(delegateArchiverClass);
    }

    public String getSiteUrl() {
        return siteUrl;
    }

    public String getMaskedToken() {
        return maskToken(apiToken);
    }

    /**
     * Masks partner Bearer tokens so secrets are never written to application logs.
     */
    public static String maskToken(String token) {
        if (isBlank(token)) {
            return "(not set)";
        }
        String trimmed = token.trim();
        if (trimmed.length() <= 8) {
            return "***";
        }
        String suffix = trimmed.substring(trimmed.length() - 4);
        if (trimmed.startsWith("ob_partner_")) {
            return "ob_partner_***" + suffix;
        }
        return trimmed.substring(0, 4) + "***" + suffix;
    }

    /**
     * Returns true only if the URL is a public http/https URL (rejecting localhost,
     * .local/.internal hosts, loopback, link-local, and RFC1918 private IPs).
     */
    public static boolean isPublicHttpUrl(String rawUrl) {
        if (isBlank(rawUrl)) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                return false;
            }
            String host = uri.getHost();
            if (isBlank(host)) {
                return false;
            }
            String lowerHost = host.toLowerCase(Locale.ROOT);
            if (lowerHost.startsWith("[") && lowerHost.endsWith("]")) {
                lowerHost = lowerHost.substring(1, lowerHost.length() - 1);
            }
            if (lowerHost.equals("localhost")
                    || lowerHost.endsWith(".localhost")
                    || lowerHost.endsWith(".local")
                    || lowerHost.endsWith(".internal")
                    || !lowerHost.contains(".") && !lowerHost.contains(":")) {
                return false;
            }
            if (isLiteralIpAddress(lowerHost)) {
                InetAddress addr = InetAddress.getByName(lowerHost);
                if (addr.isAnyLocalAddress()
                        || addr.isLoopbackAddress()
                        || addr.isLinkLocalAddress()
                        || addr.isSiteLocalAddress()
                        || addr.isMulticastAddress()) {
                    return false;
                }
                byte[] bytes = addr.getAddress();
                if (bytes.length == 16) {
                    int firstByte = bytes[0] & 0xFF;
                    // Reject IPv6 Unique Local Addresses (fc00::/7)
                    if ((firstByte & 0xFE) == 0xFC) {
                        return false;
                    }
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isLiteralIpAddress(String host) {
        if (host.contains(":")) {
            return true;
        }
        String[] parts = host.split("\\.");
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String trimTrailingSlash(String value) {
        String s = value;
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static boolean parseBoolean(String value, boolean fallback) {
        if (isBlank(value)) {
            return fallback;
        }
        if ("true".equalsIgnoreCase(value.trim())) {
            return true;
        }
        if ("false".equalsIgnoreCase(value.trim())) {
            return false;
        }
        return fallback;
    }

    private static int parseInt(String value, int fallback) {
        if (isBlank(value)) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    @Override
    public String toString() {
        return "ObraaConfig{"
                + "apiUrl='" + apiUrl + '\''
                + ", apiToken='" + getMaskedToken() + '\''
                + ", tdmReservation=" + tdmReservation
                + ", aiDisclosure='" + aiDisclosure + '\''
                + ", timeoutMs=" + timeoutMs
                + ", failOnError=" + failOnError
                + ", delegateArchiverClass='" + delegateArchiverClass + '\''
                + '}';
    }
}
