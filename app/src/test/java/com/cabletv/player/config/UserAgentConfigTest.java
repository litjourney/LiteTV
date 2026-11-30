package com.cabletv.player.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM tests for global User-Agent storage, sanitization, header merging, and reload hooks.
 */
public class UserAgentConfigTest {

    @Before
    public void setUp() {
        AppConfig.useStore(new MemoryStore());
    }

    @After
    public void tearDown() {
        AppConfig.useStore(new HawkStore());
    }

    @Test
    public void userAgent_defaultsToEmptyAndRoundTrips() {
        assertEquals("", AppConfig.getUserAgent());
        assertFalse(AppConfig.isUserAgentOverrideEnabled());

        AppConfig.setUserAgent("  AptvPlayer/1.5.13  ");
        assertEquals("AptvPlayer/1.5.13", AppConfig.getUserAgent());

        AppConfig.setUserAgentOverrideEnabled(true);
        assertTrue(AppConfig.isUserAgentOverrideEnabled());

        AppConfig.setUserAgent("");
        assertEquals("", AppConfig.getUserAgent());
    }

    @Test
    public void sanitizeUserAgent_rejectsControlCharactersAndTooLongValues() {
        assertEquals("AptvPlayer/1.5.13", AppConfig.sanitizeUserAgent(" AptvPlayer/1.5.13 "));
        assertEquals("", AppConfig.sanitizeUserAgent("   "));
        assertEquals("", AppConfig.sanitizeUserAgent(null));
        assertNull(AppConfig.sanitizeUserAgent("Bad\r\nX-Injected: 1"));
        assertNull(AppConfig.sanitizeUserAgent("Bad\nUA"));
        assertNull(AppConfig.sanitizeUserAgent("Bad\u0000UA"));

        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i <= AppConfig.MAX_USER_AGENT_LENGTH; i++) {
            tooLong.append('a');
        }
        assertNull(AppConfig.sanitizeUserAgent(tooLong.toString()));
    }

    @Test
    public void resolvePlaybackHeaders_emptyGlobalUaKeepsOriginalMap() {
        Map<String, String> channelHeaders = new HashMap<>();
        channelHeaders.put("Referer", "https://ref.example/");

        assertSame(channelHeaders, AppConfig.resolvePlaybackHeaders(channelHeaders));
        assertNull(AppConfig.resolvePlaybackHeaders(null));
    }

    @Test
    public void resolvePlaybackHeaders_defaultModeFillsMissingUaOnly() {
        AppConfig.setUserAgent("AptvPlayer/1.5.13");
        AppConfig.setUserAgentOverrideEnabled(false);

        // Channel without headers gets global UA.
        Map<String, String> fromNull = AppConfig.resolvePlaybackHeaders(null);
        assertNotNull(fromNull);
        assertEquals("AptvPlayer/1.5.13", fromNull.get("User-Agent"));

        // Channel with Referer only keeps Referer and gains global UA.
        Map<String, String> refOnly = new HashMap<>();
        refOnly.put("Referer", "https://ref.example/");
        Map<String, String> merged = AppConfig.resolvePlaybackHeaders(refOnly);
        assertEquals("AptvPlayer/1.5.13", merged.get("User-Agent"));
        assertEquals("https://ref.example/", merged.get("Referer"));

        // Channel with its own UA (any casing) keeps its own UA when override is off.
        Map<String, String> ownUa = new HashMap<>();
        ownUa.put("user-agent", "ChannelSpecificUA/1.0");
        ownUa.put("Referer", "https://ref.example/");
        assertSame(ownUa, AppConfig.resolvePlaybackHeaders(ownUa));
    }

    @Test
    public void resolvePlaybackHeaders_overrideModeReplacesChannelUaAndPreservesOtherHeaders() {
        AppConfig.setUserAgent("AptvPlayer/1.5.13");
        AppConfig.setUserAgentOverrideEnabled(true);

        Map<String, String> channelHeaders = new HashMap<>();
        channelHeaders.put("user-agent", "OldChannelUA");
        channelHeaders.put("Referer", "https://ref.example/");

        Map<String, String> merged = AppConfig.resolvePlaybackHeaders(channelHeaders);
        assertEquals("AptvPlayer/1.5.13", merged.get("User-Agent"));
        assertFalse(merged.containsKey("user-agent"));
        assertEquals("https://ref.example/", merged.get("Referer"));
        // Original map is never mutated.
        assertEquals("OldChannelUA", channelHeaders.get("user-agent"));
    }

    @Test
    public void changeClassification_triggersExpectedReloadScopes() {
        Set<String> uaKeys = new HashSet<>();
        AppConfig.OnSettingsChangedListener listener = uaKeys::addAll;
        AppConfig.addSettingsListener(listener);
        try {
            AppConfig.setUserAgent("AptvPlayer/1.5.13");
            assertTrue(AppConfig.affectsPlaylist(uaKeys));
            assertTrue(AppConfig.affectsGuide(uaKeys));
            assertTrue(AppConfig.affectsPlaybackHeaders(uaKeys));

            uaKeys.clear();
            AppConfig.setUserAgentOverrideEnabled(true);
            assertFalse(AppConfig.affectsPlaylist(uaKeys));
            assertFalse(AppConfig.affectsGuide(uaKeys));
            assertTrue(AppConfig.affectsPlaybackHeaders(uaKeys));
        } finally {
            AppConfig.removeSettingsListener(listener);
        }

        assertFalse(AppConfig.affectsPlaybackHeaders(Collections.singleton("app_m3u_url")));
    }
}
