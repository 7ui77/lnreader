package expo.modules.nativehiddenwebview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenWebViewSupportTest {
    @Test
    fun normalizesOriginsAndHandlesDefaultPortsAndCase() {
        assertEquals(
            "https://fenrirealm.com",
            HiddenWebViewSupport.normalizeOrigin("HTTPS://FenriRealm.COM:443/series/test?a=1#h"),
        )
        assertEquals(
            "http://example.com",
            HiddenWebViewSupport.normalizeOrigin("http://example.com:80/chapter"),
        )
        assertEquals(
            "https://example.com:8443",
            HiddenWebViewSupport.normalizeOrigin("https://example.com:8443/path"),
        )
        assertEquals(
            "https://[::1]:8443",
            HiddenWebViewSupport.normalizeOrigin("https://[::1]:8443/path"),
        )
    }

    @Test
    fun validatesSameOriginIncludingUnicodePaths() {
        val url = "https://fenrirealm.com/series/tiếng việt/chương 1?q=đ"
        assertEquals(url, HiddenWebViewSupport.validateSameOrigin(url, "https://fenrirealm.com"))
    }

    @Test
    fun rejectsCrossOriginUnsupportedProtocolAndMalformedUrls() {
        val crossOriginError = runCatching {
            HiddenWebViewSupport.validateSameOrigin(
                "https://evil.com/steal",
                "https://fenrirealm.com",
            )
        }.exceptionOrNull()
        assertTrue(crossOriginError is IllegalArgumentException)
        assertTrue(crossOriginError!!.message!!.contains("cross-origin"))

        for (bad in listOf("javascript:alert(1)", "data:text/html,hi", "file:///etc/passwd", "about:blank")) {
            val err = runCatching {
                HiddenWebViewSupport.validateSameOrigin(bad, "https://fenrirealm.com")
            }.exceptionOrNull()
            assertTrue("Expected failure for $bad", err is IllegalArgumentException)
            assertTrue(err!!.message!!.contains("unsupported protocol"))
        }

        for (malformed in listOf("", "not-a-url", "https://example.com:99999/", "https://exa mple.com/")) {
            val err = runCatching {
                HiddenWebViewSupport.validateSameOrigin(malformed, "https://fenrirealm.com")
            }.exceptionOrNull()
            assertTrue("Expected failure for $malformed", err is IllegalArgumentException)
            assertTrue(err!!.message!!.contains("invalid URL"))
        }
    }

    @Test
    fun classifiesSiteCheckStatusesAndFormatsHttpErrors() {
        assertEquals(
            listOf(true, true, true),
            listOf(403, 429, 503).map(HiddenWebViewSupport::isPossibleSiteCheckStatus),
        )
        assertEquals(
            listOf(false, false, false, false),
            listOf(400, 404, 500, 502).map(HiddenWebViewSupport::isPossibleSiteCheckStatus),
        )
        assertEquals(
            "fetchViaWebview: HTTP 403 (Forbidden)",
            HiddenWebViewSupport.formatHttpErrorMessage(403, "Forbidden"),
        )
        assertEquals(
            "fetchViaWebview: HTTP 503",
            HiddenWebViewSupport.formatHttpErrorMessage(503, "   "),
        )
    }

    @Test
    fun quotesJsStringsSafely() {
        assertEquals(
            "\"[id^=\\\"reader-area-\\\"] p\\\\n\\n\"",
            HiddenWebViewSupport.quoteJsString("[id^=\"reader-area-\"] p\\n\n"),
        )
    }

    @Test
    fun checksHttpAndHttpsSubframeUrls() {
        assertTrue(HiddenWebViewSupport.isHttpOrHttpsUrl("https://challenges.cloudflare.com/turnstile/v0/api.js"))
        assertTrue(HiddenWebViewSupport.isHttpOrHttpsUrl("http://example.com/frame"))
        assertFalse(HiddenWebViewSupport.isHttpOrHttpsUrl("javascript:alert(1)"))
        assertFalse(HiddenWebViewSupport.isHttpOrHttpsUrl("intent://foo"))
        assertFalse(HiddenWebViewSupport.isHttpOrHttpsUrl("not-a-url"))
    }

    @Test
    fun enforcesChallengeGracePeriodAndReuseGuard() {
        val grace = HiddenWebViewSupport.CHALLENGE_GRACE_MS
        assertFalse(HiddenWebViewSupport.shouldShortCircuitChallenge(1000L, 1000L + grace - 1L, 60_000L))
        assertTrue(HiddenWebViewSupport.shouldShortCircuitChallenge(1000L, 1000L + grace, 60_000L))
        assertTrue(HiddenWebViewSupport.shouldShortCircuitChallenge(1000L, 2000L, 2000L))

        assertTrue(HiddenWebViewSupport.canReusePooledWebView(true, true, true, false))
        assertFalse(HiddenWebViewSupport.canReusePooledWebView(false, true, true, false))
        assertFalse(HiddenWebViewSupport.canReusePooledWebView(true, false, true, false))
        assertFalse(HiddenWebViewSupport.canReusePooledWebView(true, true, false, false))
        assertFalse(HiddenWebViewSupport.canReusePooledWebView(true, true, true, true))
    }

    @Test
    fun probeAndSnapshotScriptsHaveNoBridgeGlobalsOrTimers() {
        val probe = HiddenWebViewSupport.buildReadinessProbeScript("[id^=\"reader-area-\"] p")
        val snapshot = HiddenWebViewSupport.SNAPSHOT_EXTRACTOR_SCRIPT

        for (script in listOf(probe, snapshot)) {
            assertFalse(script.contains("ReactNativeWebView"))
            assertFalse(script.contains("__lnrHiddenExtracting"))
            assertFalse(script.contains("setTimeout"))
        }
        assertTrue(probe.contains("[id^=\\\"reader-area-\\\"] p"))
        assertTrue(probe.contains("'challenge'"))
        assertTrue(probe.contains("cf-turnstile"))
        assertTrue(probe.contains("challenges.cloudflare.com"))
    }
}
