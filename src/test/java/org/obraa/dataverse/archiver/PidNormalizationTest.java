package org.obraa.dataverse.archiver;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;

class PidNormalizationTest {

    @Test
    void normalizesDoiArkAndHandleAndSkipsPermaLink() {
        assertEquals("10.7910/DVN/ABC123", DataverseMetadataMapper.normalizeSupportedPid("doi:10.7910/DVN/ABC123"));
        assertEquals("10.7910/DVN/ABC123", DataverseMetadataMapper.normalizeSupportedPid("https://doi.org/10.7910/DVN/ABC123"));

        assertEquals("ark:14373/d1abc123", DataverseMetadataMapper.normalizeSupportedPid("ark:/14373/d1abc123"));
        assertEquals("ark:14373/d1abc123", DataverseMetadataMapper.normalizeSupportedPid("ark:14373/d1abc123"));
        assertEquals("ark:14373/d1abc123", DataverseMetadataMapper.normalizeSupportedPid("https://n2t.net/ark:/14373/d1abc123"));

        assertEquals("hdl:1902.1/12345", DataverseMetadataMapper.normalizeSupportedPid("hdl:1902.1/12345"));
        assertEquals("hdl:1902.1/12345", DataverseMetadataMapper.normalizeSupportedPid("https://hdl.handle.net/1902.1/12345"));

        // PermaLink is not an OBRAA scheme -> must return null to skip cleanly
        assertNull(DataverseMetadataMapper.normalizeSupportedPid("perma:12345/abc"));
        assertNull(DataverseMetadataMapper.normalizeSupportedPid(""));
        assertNull(DataverseMetadataMapper.normalizeSupportedPid(null));
    }

    @Test
    void buildsEncodedDataverseLandingUrl() {
        String url = DataverseMetadataMapper.buildLandingUrl("https://openscience.ph/", "ark:14373/d1abc");
        assertEquals("https://openscience.ph/dataset.xhtml?persistentId=ark%3A14373%2Fd1abc", url);
    }

    @Test
    void resolvesRightsStatusFromLicenseMetadata() {
        assertEquals("public_domain",
                DataverseMetadataMapper.resolveRightsStatus("CC0 1.0", URI.create("http://creativecommons.org/publicdomain/zero/1.0")));
        assertEquals("open_license",
                DataverseMetadataMapper.resolveRightsStatus("CC BY 4.0", URI.create("https://creativecommons.org/licenses/by/4.0/")));
        assertEquals("all_rights_reserved",
                DataverseMetadataMapper.resolveRightsStatus(null, null));
    }

    @Test
    void detectsFullyDeaccessionedDatasetJson() {
        String deaccessioned = "{\"status\":\"OK\",\"data\":{\"latestVersion\":{\"versionState\":\"DEACCESSIONED\"}}}";
        String released = "{\"status\":\"OK\",\"data\":{\"latestVersion\":{\"versionState\":\"RELEASED\"}}}";
        assertTrue(ObraaReconcileCli.isDeaccessionedResponse(deaccessioned));
        assertFalse(ObraaReconcileCli.isDeaccessionedResponse(released));
        assertEquals("doi:10.7910/DVN/ABC", ObraaReconcileCli.toDataversePersistentId("10.7910/DVN/ABC"));
        assertEquals("ark:14373/d1abc", ObraaReconcileCli.toDataversePersistentId("ark:14373/d1abc"));
        assertEquals("0000-0002-1825-0097", DataverseMetadataMapper.normalizeOrcid("https://orcid.org/0000-0002-1825-0097"));
        assertNull(DataverseMetadataMapper.normalizeOrcid("not-an-orcid"));

        String listJson = "{\"items\":[{\"pid\":\"ark:14373/x3active\",\"status\":\"active\"},{\"pid\":\"ark:14373/x3old\",\"status\":\"withdrawn\"}]}";
        assertEquals(java.util.List.of("ark:14373/x3active"), ObraaReconcileCli.extractActivePids(listJson));

        String validSha = "a".repeat(64);
        assertEquals(validSha, DataverseMetadataMapper.normalizeExactSha256("SHA256", validSha.toUpperCase()));
        assertEquals(validSha, DataverseMetadataMapper.normalizeExactSha256("SHA-256", validSha));
        assertEquals(validSha, DataverseMetadataMapper.normalizeExactSha256(
                "http://id.loc.gov/vocabulary/preservation/cryptographicHashFunctions/sha256", validSha));
        assertNull(DataverseMetadataMapper.normalizeExactSha256("MD5", "d41d8cd98f00b204e9800998ecf8427e"));
        assertNull(DataverseMetadataMapper.normalizeExactSha256("SHA512", "b".repeat(128)));
        assertNull(DataverseMetadataMapper.normalizeExactSha256("SHA256", "not-a-valid-hash"));
    }
}
