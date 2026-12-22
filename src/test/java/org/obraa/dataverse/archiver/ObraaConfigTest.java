package org.obraa.dataverse.archiver;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ObraaConfigTest {

    @Test
    void resolvesMicroProfileEnvVarsAndDefaults() {
        Map<String, String> env = Map.of(
                "dataverse_archiver_obraa_api__url", "https://dx.obraa.org/",
                "dataverse_archiver_obraa_api__token", "ob_partner_secret123456abcd",
                "dataverse_archiver_obraa_tdm__reservation", "false",
                "dataverse_archiver_obraa_ai__disclosure", "computational_tool",
                "dataverse_archiver_obraa_timeout__ms", "8000",
                "dataverse_archiver_obraa_delegate__archiver__class", "edu.harvard.iq.dataverse.engine.command.impl.S3SubmitToArchiveCommand"
        );

        ObraaConfig config = ObraaConfig.fromMaps(Map.of(), env);
        assertTrue(config.isEnabled());
        assertEquals("https://dx.obraa.org", config.getApiUrl());
        assertEquals("ob_partner_***abcd", config.getMaskedToken());
        assertFalse(config.isTdmReservation());
        assertEquals("computational_tool", config.getAiDisclosure());
        assertEquals(8000, config.getTimeoutMs());
        assertFalse(config.isFailOnError());
        assertTrue(config.hasDelegateArchiver());
        assertFalse(config.toString().contains("secret123456"));
    }

    @Test
    void jvmSystemPropertiesOverrideEnvVars() {
        Map<String, String> sysProps = Map.of(
                "dataverse.archiver.obraa.api-token", "ob_partner_from_sysprop_9999",
                "dataverse.archiver.obraa.timeout-ms", "50" // below minimum -> clamped to 1000
        );
        Map<String, String> env = Map.of(
                "OBRAA_API_TOKEN", "ob_partner_from_env_0000"
        );

        ObraaConfig config = ObraaConfig.fromMaps(sysProps, env);
        assertEquals("ob_partner_***9999", config.getMaskedToken());
        assertEquals(ObraaConfig.MIN_TIMEOUT_MS, config.getTimeoutMs());
    }

    @Test
    void disabledWhenNoTokenConfigured() {
        ObraaConfig config = ObraaConfig.fromMaps(Map.of(), Map.of());
        assertFalse(config.isEnabled());
        assertEquals("(not set)", config.getMaskedToken());
    }

    @Test
    void publicUrlGuardBlocksLocalAndPrivateTargets() {
        assertTrue(ObraaConfig.isPublicHttpUrl("https://openscience.ph/dataset.xhtml?persistentId=ark:14373/d1abc"));
        assertTrue(ObraaConfig.isPublicHttpUrl("https://dataverse.harvard.edu/dataset.xhtml?persistentId=doi:10.7910/DVN/TEST"));

        assertFalse(ObraaConfig.isPublicHttpUrl("http://localhost:8080/dataset.xhtml?persistentId=doi:10.1234/test"));
        assertFalse(ObraaConfig.isPublicHttpUrl("http://127.0.0.1:8080/dataset.xhtml"));
        assertFalse(ObraaConfig.isPublicHttpUrl("http://192.168.1.50/dataset.xhtml"));
        assertFalse(ObraaConfig.isPublicHttpUrl("http://10.0.0.12/dataset.xhtml"));
        assertFalse(ObraaConfig.isPublicHttpUrl("http://172.16.4.1/dataset.xhtml"));
        assertFalse(ObraaConfig.isPublicHttpUrl("http://[::1]:8080/dataset.xhtml"));
        assertFalse(ObraaConfig.isPublicHttpUrl("https://dataverse.local/dataset.xhtml"));
        assertFalse(ObraaConfig.isPublicHttpUrl("ftp://openscience.ph/file"));
    }
}
