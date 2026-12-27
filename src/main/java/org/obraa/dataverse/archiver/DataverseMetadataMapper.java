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
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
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
     * Validates an exact file SHA-256 checksum. Never synthesizes or hashes MD5/SHA-512/metadata.
     */
    public static String normalizeExactSha256(String checksumType, String checksumValue) {
        if (checksumType == null || checksumValue == null) {
            return null;
        }
        String normalizedType = checksumType.trim().toUpperCase(Locale.ROOT).replace("-", "");
        if (!"SHA256".equals(normalizedType) && !normalizedType.endsWith("/SHA256")) {
            return null;
        }
        String cleanVal = checksumValue.trim().toLowerCase(Locale.ROOT);
        return cleanVal.matches("^[0-9a-f]{64}$") ? cleanVal : null;
    }

    /**
     * Extracts the exact cryptographic SHA-256 of the dataset's asset ONLY when the version
     * contains a single file stored with SHA-256. Returns null (leaving sha256 blank) for
     * metadata-only, multi-file, or non-SHA-256 datasets so OBRAA records are never sealed
     * with unverifiable synthetic hashes.
     */
    public static String extractExactSingleFileSha256(DatasetVersion dv, JsonObject ore) {
        try {
            List<FileMetadata> fileMetadatas = dv.getFileMetadatas();
            if (fileMetadatas == null || fileMetadatas.size() != 1) {
                return null;
            }
            FileMetadata fm = fileMetadatas.get(0);
            if (fm == null || fm.getDataFile() == null) {
                return null;
            }
            DataFile df = fm.getDataFile();
            String typeName = df.getChecksumType() != null ? df.getChecksumType().name() : null;
            return normalizeExactSha256(typeName, df.getChecksumValue());
        } catch (RuntimeException ignored) {
            // Detached JPA relation outside transaction; fall back to materialized OAI-ORE map
            return extractExactSingleFileSha256FromOre(ore);
        }
    }

    private static String extractExactSingleFileSha256FromOre(JsonObject ore) {
        if (ore == null) {
            return null;
        }
        JsonObject describes = ore.getJsonObject("ore:describes");
        if (describes == null || !describes.containsKey("ore:aggregates")) {
            return null;
        }
        JsonValue aggVal = describes.get("ore:aggregates");
        if (!(aggVal instanceof JsonArray arr) || arr.size() != 1) {
            return null;
        }
        JsonValue first = arr.get(0);
        if (!(first instanceof JsonObject fileObj) || !fileObj.containsKey("checksum")) {
            return null;
        }
        JsonValue csVal = fileObj.get("checksum");
        if (!(csVal instanceof JsonObject csObj)) {
            return null;
        }
        String type = csObj.getString("@type", csObj.getString("type", ""));
        String value = csObj.getString("@value", csObj.getString("value", ""));
        return normalizeExactSha256(type, value);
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
        payload.put("shoulder", "d1");

        List<String> subjects = extractSubjects(dv);
        if (!subjects.isEmpty()) {
            payload.put("subjects", subjects);
        }

        String language = extractLanguage(dv);
        if (language != null) {
            payload.put("language_tag", language);
        }

        List<Map<String, String>> funding = extractFunding(dv);
        if (!funding.isEmpty()) {
            payload.put("funding", funding);
        }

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

        // Only send exact single-file SHA-256 (never synthetic hashes).
        // If v1 was already sealed with a different real hash, ObraaApiClient retries cleanly without sha256 on 409.
        String sha256 = extractExactSingleFileSha256(dv, ore);
        if (sha256 != null) {
            payload.put("sha256", sha256);
        }

        return payload;
    }

    private static List<String> extractSubjects(DatasetVersion dv) {
        List<String> subjects = new ArrayList<>();
        try {
            List<DatasetField> fields = dv.getDatasetFields();
            if (fields == null) {
                return subjects;
            }
            for (DatasetField f : fields) {
                if (f == null || f.getDatasetFieldType() == null) continue;
                String name = f.getDatasetFieldType().getName();
                if ("subject".equals(name)) {
                    for (String v : f.getValues()) {
                        if (v != null && !v.isBlank() && !subjects.contains(v.trim())) {
                            subjects.add(v.trim());
                        }
                    }
                } else if ("keyword".equals(name)) {
                    for (var compound : f.getDatasetFieldCompoundValues()) {
                        for (DatasetField child : compound.getChildDatasetFields()) {
                            if (child.getDatasetFieldType() != null && "keywordValue".equals(child.getDatasetFieldType().getName())) {
                                String v = child.getValue();
                                if (v != null && !v.isBlank() && !subjects.contains(v.trim())) {
                                    subjects.add(v.trim());
                                }
                            }
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Detached JPA relation
        }
        return subjects.size() > 30 ? subjects.subList(0, 30) : subjects;
    }

    private static String extractLanguage(DatasetVersion dv) {
        try {
            List<DatasetField> fields = dv.getDatasetFields();
            if (fields == null) return null;
            for (DatasetField f : fields) {
                if (f != null && f.getDatasetFieldType() != null && "language".equals(f.getDatasetFieldType().getName())) {
                    for (String v : f.getValues()) {
                        if (v != null && !v.isBlank()) {
                            return v.trim().length() > 16 ? v.trim().substring(0, 16) : v.trim();
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Detached JPA relation
        }
        return null;
    }

    private static List<Map<String, String>> extractFunding(DatasetVersion dv) {
        List<Map<String, String>> funding = new ArrayList<>();
        try {
            List<DatasetField> fields = dv.getDatasetFields();
            if (fields == null) return funding;
            for (DatasetField f : fields) {
                if (f == null || f.getDatasetFieldType() == null || !"grantNumber".equals(f.getDatasetFieldType().getName())) continue;
                for (var compound : f.getDatasetFieldCompoundValues()) {
                    String agency = null;
                    String number = null;
                    for (DatasetField child : compound.getChildDatasetFields()) {
                        if (child.getDatasetFieldType() == null) continue;
                        String cn = child.getDatasetFieldType().getName();
                        if ("grantNumberAgency".equals(cn) && child.getValue() != null && !child.getValue().isBlank()) {
                            agency = child.getValue().trim();
                        } else if ("grantNumberValue".equals(cn) && child.getValue() != null && !child.getValue().isBlank()) {
                            number = child.getValue().trim();
                        }
                    }
                    if (agency != null) {
                        Map<String, String> entry = new LinkedHashMap<>();
                        entry.put("funder_name", agency);
                        if (number != null) {
                            entry.put("award_number", number);
                        }
                        funding.add(entry);
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Detached JPA relation
        }
        return funding;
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
}
