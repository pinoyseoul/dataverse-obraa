package org.obraa.dataverse.archiver;

import edu.harvard.iq.dataverse.DataFile;
import edu.harvard.iq.dataverse.Dataset;
import edu.harvard.iq.dataverse.DatasetAuthor;
import edu.harvard.iq.dataverse.DatasetField;
import edu.harvard.iq.dataverse.DatasetVersion;
import edu.harvard.iq.dataverse.FileMetadata;
import edu.harvard.iq.dataverse.GlobalId;
import edu.harvard.iq.dataverse.TermsOfUseAndAccess;
import edu.harvard.iq.dataverse.license.License;
import edu.harvard.iq.dataverse.util.SystemConfig;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Maps a released Harvard Dataverse DatasetVersion (with any supported PID:
 * DOI, ARK, or Handle) to the canonical OBRAA Partner API snake_case payload.
 */
public final class DataverseMetadataMapper {

    private static final int MAX_DESCRIPTION_LENGTH = 2048;
    private static final String MANAGED_NAAN_PREFIX = "ark:35919/";

    private DataverseMetadataMapper() {
    }

    /**
     * Normalizes a Dataverse GlobalId string to OBRAA's canonical PID syntax.
     * Supports DOI (10.xxxx/...), ARK (ark:naan/...), and Handle (hdl:...).
     * Returns null for unsupported protocols (such as perma:).
     */
    public static String normalizeSupportedPid(String rawPid) {
        if (rawPid == null || rawPid.isBlank()) {
            return null;
        }
        String s = rawPid.trim();
        String lower = s.toLowerCase(Locale.ROOT);

        // DOI forms
        if (lower.startsWith("https://doi.org/")) {
            s = s.substring("https://doi.org/".length());
            lower = s.toLowerCase(Locale.ROOT);
        } else if (lower.startsWith("http://doi.org/")) {
            s = s.substring("http://doi.org/".length());
            lower = s.toLowerCase(Locale.ROOT);
        } else if (lower.startsWith("https://dx.doi.org/")) {
            s = s.substring("https://dx.doi.org/".length());
            lower = s.toLowerCase(Locale.ROOT);
        } else if (lower.startsWith("doi:")) {
            s = s.substring(4);
            lower = s.toLowerCase(Locale.ROOT);
        }
        if (s.startsWith("10.") && s.contains("/")) {
            return s;
        }

        // ARK forms (normalize classic ark:/ to modern ark:)
        if (lower.startsWith("https://n2t.net/ark:/")) {
            return "ark:" + s.substring("https://n2t.net/ark:/".length());
        }
        if (lower.startsWith("https://n2t.net/ark:")) {
            return "ark:" + s.substring("https://n2t.net/ark:".length());
        }
        if (lower.startsWith("ark:/")) {
            String rest = s.substring(5);
            while (rest.startsWith("/")) {
                rest = rest.substring(1);
            }
            return rest.contains("/") ? "ark:" + rest : null;
        }
        if (lower.startsWith("ark:")) {
            String rest = s.substring(4);
            while (rest.startsWith("/")) {
                rest = rest.substring(1);
            }
            return rest.contains("/") ? "ark:" + rest : null;
        }

        // Handle forms
        if (lower.startsWith("https://hdl.handle.net/")) {
            String rest = s.substring("https://hdl.handle.net/".length());
            return rest.contains("/") ? "hdl:" + rest : null;
        }
        if (lower.startsWith("http://hdl.handle.net/")) {
            String rest = s.substring("http://hdl.handle.net/".length());
            return rest.contains("/") ? "hdl:" + rest : null;
        }
        if (lower.startsWith("hdl:")) {
            String rest = s.substring(4);
            return rest.contains("/") ? "hdl:" + rest : null;
        }

        // Unsupported scheme (e.g. perma:)
        return null;
    }

    /**
     * Builds the canonical Dataverse landing page URL for a dataset GlobalId.
     */
    public static String buildLandingUrl(String siteUrl, String rawGlobalId) {
        if (siteUrl == null || siteUrl.isBlank() || rawGlobalId == null || rawGlobalId.isBlank()) {
            return "";
        }
        String base = siteUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String encodedPid = URLEncoder.encode(rawGlobalId.trim(), StandardCharsets.UTF_8);
        return base + "/dataset.xhtml?persistentId=" + encodedPid;
    }

    /**
     * Maps Dataverse License metadata to OBRAA's canonical rights_status enum.
     */
    public static String resolveRightsStatus(String licenseName, URI licenseUri) {
        String name = licenseName == null ? "" : licenseName.toLowerCase(Locale.ROOT);
        String uri = licenseUri == null ? "" : licenseUri.toString().toLowerCase(Locale.ROOT);
        if (name.contains("cc0") || name.contains("public domain") || uri.contains("publicdomain/zero")) {
            return "public_domain";
        }
        if (!name.isBlank() || !uri.isBlank()) {
            return "open_license";
        }
        return "all_rights_reserved";
    }

    /**
     * Computes a privacy-safe dataset fingerprint from file checksums only (never exposing filenames).
     */
    public static String computePrivacySafeManifestSha256(List<FileMetadata> fileMetadatas) {
        if (fileMetadatas == null || fileMetadatas.isEmpty()) {
            return null;
        }
        List<String> entries = new ArrayList<>();
        String singleSha256 = null;
        int checksumCount = 0;

        for (FileMetadata fm : fileMetadatas) {
            if (fm == null || fm.getDataFile() == null) {
                continue;
            }
            DataFile df = fm.getDataFile();
            String val = df.getChecksumValue();
            if (val == null || val.isBlank()) {
                continue;
            }
            DataFile.ChecksumType type = df.getChecksumType();
            String typeLabel = type != null ? type.name() : "UNKNOWN";
            String cleanVal = val.trim().toLowerCase(Locale.ROOT);
            entries.add(typeLabel + ":" + cleanVal);
            checksumCount++;
            if (type == DataFile.ChecksumType.SHA256 && cleanVal.matches("^[0-9a-f]{64}$")) {
                singleSha256 = cleanVal;
            }
        }

        if (checksumCount == 0) {
            return null;
        }
        if (checksumCount == 1 && singleSha256 != null) {
            return singleSha256;
        }

        Collections.sort(entries);
        return sha256Hex(String.join("\n", entries));
    }

    /**
     * Builds the canonical OBRAA POST /api/link/upsert JSON payload map from a released DatasetVersion.
     */
    public static Map<String, Object> toUpsertPayload(DatasetVersion dv, ObraaConfig config) {
        return toUpsertPayload(dv, null, config);
    }

    /**
     * Builds the canonical OBRAA POST /api/link/upsert JSON payload map from a released DatasetVersion,
     * falling back to the already-materialized OAI-ORE JsonObject if any JPA relation is lazily detached.
     */
    public static Map<String, Object> toUpsertPayload(DatasetVersion dv, JsonObject ore, ObraaConfig config) {
        Dataset dataset = dv.getDataset();
        GlobalId globalId = dataset != null ? dataset.getGlobalId() : null;
        String rawGlobalId = globalId != null ? globalId.asString() : null;
        String normalizedPid = normalizeSupportedPid(rawGlobalId);
        if (normalizedPid == null) {
            return null;
        }

        String siteUrl = !config.getSiteUrl().isBlank()
                ? config.getSiteUrl()
                : safeSystemSiteUrl();
        String landingUrl = buildLandingUrl(siteUrl, rawGlobalId);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("pid", normalizedPid);
        payload.put("url", landingUrl);

        String title = safeTitle(dv, ore);
        payload.put("title", (title != null && !title.isBlank()) ? title.trim() : normalizedPid);

        List<String> creators = extractCreators(dv, ore);
        if (!creators.isEmpty()) {
            payload.put("creators", creators);
        }

        String description = extractPlainDescription(dv, ore);
        if (description != null) {
            payload.put("description", description);
        }

        String releaseDate = extractReleaseDate(dataset, dv);
        if (releaseDate != null) {
            payload.put("release_date", releaseDate);
        }

        payload.put("resource_type", "Dataset");

        String ownerName = safeOwnerName(dataset);
        if (ownerName != null) {
            payload.put("publisher", ownerName);
            payload.put("published_in", ownerName);
        }

        String creatorOrcid = extractPrimaryCreatorOrcid(dv);
        if (creatorOrcid != null) {
            payload.put("creator_orcid", creatorOrcid);
        }

        String licenseName = null;
        URI licenseUri = null;
        try {
            TermsOfUseAndAccess terms = dv.getTermsOfUseAndAccess();
            License license = terms != null ? terms.getLicense() : null;
            licenseName = license != null ? license.getName() : null;
            licenseUri = license != null ? license.getUri() : null;
        } catch (RuntimeException ignored) {
            // Detached JPA relation outside transaction; fall back cleanly
        }
        if (licenseName != null && !licenseName.isBlank()) {
            payload.put("license", licenseName.trim());
        }
        payload.put("rights_status", resolveRightsStatus(licenseName, licenseUri));

        payload.put("tdm_reservation", config.isTdmReservation());
        payload.put("ai_disclosure", config.getAiDisclosure());
        payload.put("source_platform", "dataverse");

        Long majorVersion = dv.getVersionNumber();
        if (majorVersion != null && majorVersion > 0) {
            payload.put("version", majorVersion);
        }

        // Only attach initial sha256 on v1.0 (avoid 409 IMMUTABLE_INITIAL_FINGERPRINT on v1.1 / v2.0+)
        if (isInitialVersion(dv)) {
            String sha256 = safeManifestSha256(dv);
            if (sha256 == null && normalizedPid.toLowerCase(Locale.ROOT).startsWith(MANAGED_NAAN_PREFIX)) {
                sha256 = sha256Hex(normalizedPid + "|" + payload.get("title") + "|" + landingUrl);
            }
            if (sha256 != null) {
                payload.put("sha256", sha256);
            }
        }

        return payload;
    }

    private static boolean isInitialVersion(DatasetVersion dv) {
        Long major = dv.getVersionNumber();
        Long minor = dv.getMinorVersionNumber();
        if (major == null) {
            return true;
        }
        return major == 1L && (minor == null || minor == 0L);
    }

    private static String safeTitle(DatasetVersion dv, JsonObject ore) {
        try {
            String title = dv.getTitle();
            if (title != null && !title.isBlank()) {
                return title.trim();
            }
        } catch (RuntimeException ignored) {
            // Fall back to ORE map
        }
        JsonObject describes = ore != null ? ore.getJsonObject("ore:describes") : null;
        if (describes != null && describes.containsKey("title")) {
            JsonValue val = describes.get("title");
            if (val instanceof JsonString js && !js.getString().isBlank()) {
                return js.getString().trim();
            }
        }
        return null;
    }

    private static String safeOwnerName(Dataset dataset) {
        try {
            if (dataset != null && dataset.getOwner() != null && dataset.getOwner().getName() != null
                    && !dataset.getOwner().getName().isBlank()) {
                return dataset.getOwner().getName().trim();
            }
        } catch (RuntimeException ignored) {
            // Detached JPA owner
        }
        return null;
    }

    private static String safeManifestSha256(DatasetVersion dv) {
        try {
            return computePrivacySafeManifestSha256(dv.getFileMetadatas());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static List<String> extractCreators(DatasetVersion dv, JsonObject ore) {
        List<String> creators = new ArrayList<>();
        try {
            List<DatasetAuthor> authors = dv.getDatasetAuthors();
            if (authors != null) {
                for (DatasetAuthor author : authors) {
                    if (author == null) {
                        continue;
                    }
                    DatasetField nameField = author.getName();
                    if (nameField != null) {
                        String name = nameField.getDisplayValue();
                        if (name != null && !name.isBlank()) {
                            creators.add(name.trim());
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Fall back to ORE map below
        }
        if (creators.isEmpty() && ore != null) {
            JsonObject describes = ore.getJsonObject("ore:describes");
            if (describes != null && describes.containsKey("author")) {
                JsonValue authorVal = describes.get("author");
                if (authorVal instanceof JsonArray arr) {
                    for (JsonValue item : arr) {
                        if (item instanceof JsonObject obj && obj.containsKey("authorName")) {
                            String n = obj.getString("authorName", "").trim();
                            if (!n.isEmpty()) {
                                creators.add(n);
                            }
                        }
                    }
                } else if (authorVal instanceof JsonObject obj && obj.containsKey("authorName")) {
                    String n = obj.getString("authorName", "").trim();
                    if (!n.isEmpty()) {
                        creators.add(n);
                    }
                }
            }
        }
        return creators;
    }

    private static String extractPrimaryCreatorOrcid(DatasetVersion dv) {
        try {
            List<DatasetAuthor> authors = dv.getDatasetAuthors();
            if (authors == null) {
                return null;
            }
            for (DatasetAuthor author : authors) {
                if (author == null) {
                    continue;
                }
                if ("ORCID".equalsIgnoreCase(author.getIdType())) {
                    String normalized = normalizeOrcid(author.getIdValue());
                    if (normalized != null) {
                        return normalized;
                    }
                }
            }
        } catch (RuntimeException ignored) {
            return null;
        }
        return null;
    }

    public static String normalizeOrcid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        if (s.toLowerCase(Locale.ROOT).startsWith("https://orcid.org/")) {
            s = s.substring("https://orcid.org/".length());
        } else if (s.toLowerCase(Locale.ROOT).startsWith("http://orcid.org/")) {
            s = s.substring("http://orcid.org/".length());
        }
        return s.matches("^\\d{4}-\\d{4}-\\d{4}-\\d{3}[\\dX]$") ? s : null;
    }

    private static String extractPlainDescription(DatasetVersion dv, JsonObject ore) {
        String desc = null;
        try {
            desc = dv.getDescriptionPlainText();
        } catch (RuntimeException ignored) {
            // Detached JPA relation
        }
        if (desc == null || desc.isBlank()) {
            return null;
        }
        String trimmed = desc.trim();
        if (trimmed.length() > MAX_DESCRIPTION_LENGTH) {
            return trimmed.substring(0, MAX_DESCRIPTION_LENGTH);
        }
        return trimmed;
    }

    private static String extractReleaseDate(Dataset dataset, DatasetVersion dv) {
        String formatted = dataset.getPublicationDateFormattedYYYYMMDD();
        if (formatted != null && !formatted.isBlank()) {
            return formatted.trim();
        }
        Date releaseTime = dv.getReleaseTime();
        if (releaseTime != null) {
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd");
            sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
            return sdf.format(releaseTime);
        }
        return null;
    }

    private static String safeSystemSiteUrl() {
        try {
            String url = SystemConfig.getDataverseSiteUrlStatic();
            return url != null ? url.trim() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable in JVM", e);
        }
    }
}
