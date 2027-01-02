package expo.modules.nativehiddenwebview

/**
 * Pure Kotlin helpers for [NativeHiddenWebViewModule] so JVM unit tests run
 * without Android SDK stubs or org.json mocks.
 */
object HiddenWebViewSupport {
    const val HIDDEN_VIEWPORT_WIDTH_DP = 390
    const val HIDDEN_VIEWPORT_HEIGHT_DP = 844
    const val HIDDEN_OFFSCREEN_OFFSET_DP = HIDDEN_VIEWPORT_WIDTH_DP + 100
    const val LOADING_POLL_INTERVAL_MS = 150L
    const val SELECTOR_POLL_INTERVAL_MS = 250L
    const val MIN_EXTRACTION_WAIT_MS = 1000L
    const val EXTRACTION_DEADLINE_MARGIN_MS = 500L
    const val CHALLENGE_GRACE_MS = 5000L
    const val IDLE_WEBVIEW_EVICT_MS = 60_000L

    private val SCHEME_PREFIX_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private val VALID_SCHEME_REGEX = Regex("^[a-z][a-z0-9+.-]*$")
    private val DIGITS_ONLY_REGEX = Regex("^[0-9]+$")

    /**
     * Cloudflare sends its check pages with these statuses, so a page that
     * answers with one is read before the request fails: only the page tells a
     * check from an ordinary error.
     */
    fun isPossibleSiteCheckStatus(statusCode: Int): Boolean =
        statusCode == 403 || statusCode == 429 || statusCode == 503

    fun formatHttpErrorMessage(statusCode: Int, reasonPhrase: String?): String {
        val reason = reasonPhrase?.trim().orEmpty()
        return if (reason.isNotEmpty()) {
            "fetchViaWebview: HTTP $statusCode ($reason)"
        } else {
            "fetchViaWebview: HTTP $statusCode"
        }
    }

    fun normalizeOrigin(url: String): String {
        val trimmed = url.trim()
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) {
            if (SCHEME_PREFIX_REGEX.containsMatchIn(trimmed)) {
                throw IllegalArgumentException("fetchViaWebview: unsupported protocol")
            }
            throw IllegalArgumentException("fetchViaWebview: invalid URL")
        }

        val scheme = trimmed.substring(0, schemeSep).lowercase()
        if (!VALID_SCHEME_REGEX.matches(scheme)) {
            throw IllegalArgumentException("fetchViaWebview: invalid URL")
        }
        if (scheme != "http" && scheme != "https") {
            throw IllegalArgumentException("fetchViaWebview: unsupported protocol")
        }

        val rest = trimmed.substring(schemeSep + 3)
        val authorityEnd = rest.indexOfAny(charArrayOf('/', '?', '#')).let { idx ->
            if (idx == -1) rest.length else idx
        }
        val rawAuthority = rest.substring(0, authorityEnd)
        val hostPort = rawAuthority.substringAfterLast('@')
        if (hostPort.isBlank()) {
            throw IllegalArgumentException("fetchViaWebview: invalid URL")
        }

        val host: String
        val port: String?
        if (hostPort.startsWith("[")) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket <= 1) {
                throw IllegalArgumentException("fetchViaWebview: invalid URL")
            }
            val ipv6Host = hostPort.substring(0, closeBracket + 1).lowercase()
            if (ipv6Host.any { it.isWhitespace() }) {
                throw IllegalArgumentException("fetchViaWebview: invalid URL")
            }
            val afterBracket = hostPort.substring(closeBracket + 1)
            port = when {
                afterBracket.isEmpty() -> null
                afterBracket.startsWith(":") -> afterBracket.substring(1).ifEmpty { null }
                else -> throw IllegalArgumentException("fetchViaWebview: invalid URL")
            }
            host = ipv6Host
        } else {
            val colonIdx = hostPort.indexOf(':')
            if (colonIdx == -1) {
                host = hostPort.lowercase()
                port = null
            } else {
                if (hostPort.indexOf(':', colonIdx + 1) != -1) {
                    throw IllegalArgumentException("fetchViaWebview: invalid URL")
                }
                host = hostPort.substring(0, colonIdx).lowercase()
                port = hostPort.substring(colonIdx + 1).ifEmpty { null }
            }
            if (host.isBlank() || host.any { it.isWhitespace() }) {
                throw IllegalArgumentException("fetchViaWebview: invalid URL")
            }
        }

        val normalizedPort = if (port != null) {
            if (!DIGITS_ONLY_REGEX.matches(port)) {
                throw IllegalArgumentException("fetchViaWebview: invalid URL")
            }
            val portNum = port.toIntOrNull()
                ?: throw IllegalArgumentException("fetchViaWebview: invalid URL")
            if (portNum !in 0..65535) {
                throw IllegalArgumentException("fetchViaWebview: invalid URL")
            }
            val isDefault = (scheme == "http" && portNum == 80) ||
                (scheme == "https" && portNum == 443)
            if (isDefault) null else portNum.toString()
        } else {
            null
        }

        return if (normalizedPort != null) {
            "$scheme://$host:$normalizedPort"
        } else {
            "$scheme://$host"
        }
    }

    fun validateSameOrigin(url: String, allowedOrigin: String): String {
        val targetOrigin = normalizeOrigin(url)
        val expectedOrigin = normalizeOrigin(allowedOrigin)
        if (targetOrigin != expectedOrigin) {
            throw IllegalArgumentException(
                "fetchViaWebview: cross-origin URL ($targetOrigin) is not allowed for $expectedOrigin",
            )
        }
        return url
    }

    fun isHttpOrHttpsUrl(url: String): Boolean =
        try {
            normalizeOrigin(url)
            true
        } catch (_: IllegalArgumentException) {
            false
        }

    fun shouldShortCircuitChallenge(
        firstSeenAtMs: Long,
        nowMs: Long,
        extractionDeadlineMs: Long,
    ): Boolean =
        nowMs >= extractionDeadlineMs || (nowMs - firstSeenAtMs) >= CHALLENGE_GRACE_MS

    fun canReusePooledWebView(
        sameContext: Boolean,
        sameAttachMode: Boolean,
        containerStillAttached: Boolean,
        rendererGone: Boolean,
    ): Boolean =
        sameContext && sameAttachMode && containerStillAttached && !rendererGone

    fun quoteJsString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun extractionWaitBudgetMs(timeoutMs: Long): Long =
        maxOf(MIN_EXTRACTION_WAIT_MS, timeoutMs - EXTRACTION_DEADLINE_MARGIN_MS)

    /**
     * Synchronous, side-effect-free readiness probe evaluated via
     * WebView.evaluateJavascript without registering any JS bridge or globals.
     */
    fun buildReadinessProbeScript(waitForSelector: String?): String {
        val selectorLiteral = if (waitForSelector != null) {
            quoteJsString(waitForSelector)
        } else {
            "null"
        }
        return """
            (function() {
              try {
                if (document.readyState !== 'complete') {
                  return { status: 'loading' };
                }
                var selector = $selectorLiteral;
                if (selector !== null) {
                  var matches = document.querySelectorAll(selector);
                  var hasContent = Array.prototype.some.call(matches, function(el) {
                    return (el.textContent || '').trim().length > 0;
                  });
                  if (!hasContent) {
                    var titles = [
                      'just a moment...',
                      'attention required! | cloudflare',
                      'one moment...',
                      'un instant...',
                      'bot verification'
                    ];
                    var title = (document.title || '').trim().toLowerCase();
                    var bodyText = (document.body && document.body.innerText) || '';
                    var hasChallenge =
                      titles.indexOf(title) !== -1 ||
                      /\bcloudflare\b/.test(title) ||
                      !!document.querySelector(
                        '#challenge-form, #challenge-stage, #challenge-running, #cf-challenge-running, iframe[src*="challenges.cloudflare.com"], .cf-turnstile, input[name="cf-turnstile-response"], [id^="cf-chl-widget-"]'
                      ) ||
                      /confirm you['\u2019]re human/i.test(bodyText);
                    return { status: hasChallenge ? 'challenge' : 'waiting' };
                  }
                }
                return { status: 'ready' };
              } catch (err) {
                return {
                  status: 'error',
                  message: String(err && err.message ? err.message : err)
                };
              }
            })();
        """.trimIndent()
    }

    /**
     * Synchronous, side-effect-free DOM snapshot script evaluated via
     * WebView.evaluateJavascript without registering any JS bridge or globals.
     */
    val SNAPSHOT_EXTRACTOR_SCRIPT: String = """
        (function() {
          try {
            return {
              status: 'snapshot',
              url: window.location.href || '',
              title: document.title || '',
              html: document.documentElement ? document.documentElement.outerHTML : ''
            };
          } catch (err) {
            return {
              status: 'error',
              message: String(err && err.message ? err.message : err)
            };
          }
        })();
    """.trimIndent()
}
