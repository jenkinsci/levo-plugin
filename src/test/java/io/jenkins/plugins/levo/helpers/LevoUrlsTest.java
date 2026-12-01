package io.jenkins.plugins.levo.helpers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LevoUrlsTest {

    @Test
    void derivesRegionHostsFromApiHost() {
        assertEquals("https://satellite.levo.ai", LevoUrls.satelliteFor("https://api.levo.ai", null));
        assertEquals("https://satellite.dev.levo.ai", LevoUrls.satelliteFor("https://api.dev.levo.ai/", null));
        assertEquals("https://satellite.india-1.levo.ai", LevoUrls.satelliteFor("https://api.india-1.levo.ai", ""));
        assertEquals("https://app.dev.levo.ai", LevoUrls.appFor("https://api.dev.levo.ai"));
        assertEquals("http://app.levo.local:8080", LevoUrls.appFor("http://api.levo.local:8080"));
    }

    @Test
    void overrideWins() {
        assertEquals("https://sat.example.com", LevoUrls.satelliteFor("https://api.levo.ai", " https://sat.example.com/ "));
    }

    @Test
    void unconventionalHostFallsBackToDefaults() {
        assertEquals(LevoUrls.DEFAULT_SATELLITE_URL, LevoUrls.satelliteFor("https://levo.corp.example.com", null));
        assertEquals(LevoUrls.DEFAULT_APP_URL, LevoUrls.appFor("https://levo.corp.example.com"));
        assertFalse(LevoUrls.isConventionalApiHost("https://levo.corp.example.com"));
        assertTrue(LevoUrls.isConventionalApiHost("https://api.levo.ai"));
        assertEquals(LevoUrls.DEFAULT_APP_URL, LevoUrls.appFor(null));
        assertEquals(LevoUrls.DEFAULT_API_URL, LevoUrls.apiUrl("  "));
    }

    @Test
    void scanLink() {
        assertEquals("https://app.levo.ai/scans/dast/abc-123/summary", LevoUrls.scanLink("https://api.levo.ai", "abc-123"));
        assertEquals("https://app.dev.levo.ai/scans/dast/x/summary", LevoUrls.scanLink("https://api.dev.levo.ai", "x"));
        assertNull(LevoUrls.scanLink("https://api.levo.ai", "unknown"));
        assertNull(LevoUrls.scanLink("https://api.levo.ai", ""));
        assertNull(LevoUrls.scanLink("https://api.levo.ai", null));
    }
}
