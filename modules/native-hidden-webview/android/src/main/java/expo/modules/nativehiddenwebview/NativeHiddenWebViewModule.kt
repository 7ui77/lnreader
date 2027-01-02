package expo.modules.nativehiddenwebview

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import expo.modules.kotlin.Promise
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.lang.ref.WeakReference
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.math.roundToInt

class NativeHiddenWebViewModule : Module() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeSession: ActiveSession? = null
    private var pooledWebView: PooledWebView? = null
    private var idleEvictRunnable: Runnable? = null

    override fun definition() = ModuleDefinition {
        Name("NativeHiddenWebView")

        OnDestroy {
            mainHandler.post {
                cancelActiveSession(null, "fetchViaWebview: HiddenWebViewHost unmounted")
                destroyPooledWebView()
            }
        }

        OnActivityDestroys {
            mainHandler.post {
                cancelActiveSession(null, "fetchViaWebview: HiddenWebViewHost unmounted")
                destroyPooledWebView()
            }
        }

        AsyncFunction("fetchPage") {
            requestId: Int,
            url: String,
            allowedOrigin: String,
            userAgent: String,
            waitForSelector: String?,
            timeoutMs: Int,
            settleMs: Int,
            promise: Promise,
            ->
            mainHandler.post {
                startSession(
                    requestId = requestId,
                    url = url,
                    allowedOrigin = allowedOrigin,
                    userAgent = userAgent,
                    waitForSelector = waitForSelector,
                    timeoutMs = timeoutMs.coerceAtLeast(1000).toLong(),
                    settleMs = settleMs.coerceAtLeast(0).toLong(),
                    promise = promise,
                )
            }
        }

        Function("cancelRequest") { requestId: Int ->
            mainHandler.post {
                cancelActiveSession(requestId, "fetchViaWebview: request cancelled")
            }
        }
    }

    private class TouchIgnoringFrameLayout(context: Context) : FrameLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false
        override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = false
    }

    private class PooledWebView(
        val webView: WebView,
        val container: TouchIgnoringFrameLayout,
        val contextRef: WeakReference<Context>,
        val attachedToContentRoot: Boolean,
        var userAgent: String,
    )

    private class ActiveSession(
        val requestId: Int,
        val allowedOrigin: String,
        val waitForSelector: String?,
        val settleMs: Long,
        val extractionDeadlineMs: Long,
        val promise: Promise,
        val webView: WebView,
        val container: TouchIgnoringFrameLayout,
        val contextRef: WeakReference<Context>,
        val attachedToContentRoot: Boolean,
        val userAgent: String,
        var topFrameUrl: String,
        var heldHttpError: String? = null,
        var loadGeneration: Int = 0,
        var pollingGeneration: Int = -1,
        var challengeFirstSeenAtMs: Long? = null,
        var rendererGone: Boolean = false,
        var settled: Boolean = false,
        var pendingPollRunnable: Runnable? = null,
        var pendingSettleRunnable: Runnable? = null,
        var timeoutRunnable: Runnable? = null,
    )

    @SuppressLint("SetJavaScriptEnabled")
    private fun startSession(
        requestId: Int,
        url: String,
        allowedOrigin: String,
        userAgent: String,
        waitForSelector: String?,
        timeoutMs: Long,
        settleMs: Long,
        promise: Promise,
    ) {
        cancelActiveSession(null, "fetchViaWebview: superseded by a newer request")
        cancelIdleEviction()

        val validatedUrl = try {
            HiddenWebViewSupport.validateSameOrigin(url, allowedOrigin)
        } catch (err: IllegalArgumentException) {
            promise.reject(ERROR_CODE, err.message ?: "fetchViaWebview: invalid URL", err)
            return
        }

        val activity = appContext.currentActivity?.takeIf { !it.isFinishing && !it.isDestroyed }
        val context = activity ?: appContext.reactContext
        if (context == null) {
            promise.reject(ERROR_CODE, "fetchViaWebview: Android context is unavailable", null)
            return
        }

        val contentRoot = activity?.findViewById<ViewGroup>(android.R.id.content)
        val wantsAttached = contentRoot != null
        val webView: WebView
        val container: TouchIgnoringFrameLayout
        try {
            val pooled = pooledWebView
            val reusable = pooled != null && HiddenWebViewSupport.canReusePooledWebView(
                sameContext = pooled.contextRef.get() === context,
                sameAttachMode = pooled.attachedToContentRoot == wantsAttached,
                containerStillAttached = !wantsAttached || pooled.container.parent === contentRoot,
                rendererGone = false,
            )
            if (reusable && pooled != null) {
                pooledWebView = null
                webView = pooled.webView
                container = pooled.container
                if (userAgent.isNotBlank() && pooled.userAgent != userAgent) {
                    webView.settings.userAgentString = userAgent
                }
                try {
                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)
                    cookieManager.setAcceptThirdPartyCookies(webView, true)
                } catch (_: Throwable) {
                    // CookieManager may be unavailable on stripped WebView builds.
                }
                webView.onResume()
            } else {
                destroyPooledWebView()
                val density = context.resources.displayMetrics.density
                val widthPx = (HiddenWebViewSupport.HIDDEN_VIEWPORT_WIDTH_DP * density).roundToInt()
                val heightPx = (HiddenWebViewSupport.HIDDEN_VIEWPORT_HEIGHT_DP * density).roundToInt()
                val offscreenOffsetPx = HiddenWebViewSupport.HIDDEN_OFFSCREEN_OFFSET_DP * density

                webView = WebView(context).apply {
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        setSupportMultipleWindows(false)
                        allowFileAccess = false
                        allowContentAccess = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        mediaPlaybackRequiresUserGesture = true
                        builtInZoomControls = false
                        displayZoomControls = false
                        if (userAgent.isNotBlank()) {
                            userAgentString = userAgent
                        }
                    }
                    isFocusable = false
                    isFocusableInTouchMode = false
                    isClickable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }

                try {
                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)
                    cookieManager.setAcceptThirdPartyCookies(webView, true)
                } catch (_: Throwable) {
                    // CookieManager may be unavailable on stripped WebView builds.
                }

                container = TouchIgnoringFrameLayout(context).apply {
                    // Keep View.VISIBLE with alpha=0 off-screen so IntersectionObserver-virtualized
                    // SPAs keep a mobile-sized layout viewport instead of unmounting content.
                    visibility = View.VISIBLE
                    alpha = 0f
                    translationX = -offscreenOffsetPx
                    translationY = 0f
                    isFocusable = false
                    isFocusableInTouchMode = false
                    isClickable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    addView(
                        webView,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                }

                if (contentRoot != null) {
                    contentRoot.addView(container, FrameLayout.LayoutParams(widthPx, heightPx))
                } else {
                    val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
                    val heightSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
                    container.measure(widthSpec, heightSpec)
                    container.layout(0, 0, widthPx, heightPx)
                }
            }
        } catch (err: Throwable) {
            promise.reject(
                ERROR_CODE,
                err.message ?: "fetchViaWebview: failed to initialize WebView",
                err,
            )
            return
        }

        val extractionDeadlineMs =
            SystemClock.elapsedRealtime() + HiddenWebViewSupport.extractionWaitBudgetMs(timeoutMs)

        val session = ActiveSession(
            requestId = requestId,
            allowedOrigin = allowedOrigin,
            waitForSelector = waitForSelector,
            settleMs = settleMs,
            extractionDeadlineMs = extractionDeadlineMs,
            promise = promise,
            webView = webView,
            container = container,
            contextRef = WeakReference(context),
            attachedToContentRoot = wantsAttached,
            userAgent = userAgent,
            topFrameUrl = validatedUrl,
        )
        activeSession = session

        webView.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?,
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?,
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?,
            ): Boolean {
                result?.cancel()
                return true
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest,
            ): Boolean {
                if (session.settled) {
                    return true
                }
                val targetUrl = request.url?.toString() ?: return true
                if (targetUrl == "about:blank") {
                    // Android WebViewClient returns false to allow navigation.
                    return false
                }
                if (!request.isForMainFrame) {
                    // Allow http(s) subframe navigations (e.g. Turnstile iframes).
                    return !HiddenWebViewSupport.isHttpOrHttpsUrl(targetUrl)
                }
                return try {
                    HiddenWebViewSupport.validateSameOrigin(targetUrl, session.allowedOrigin)
                    session.topFrameUrl = targetUrl
                    false
                } catch (err: IllegalArgumentException) {
                    failSession(
                        session,
                        err.message ?: "fetchViaWebview: cross-origin URL is not allowed",
                    )
                    true
                }
            }

            override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                if (session.settled || pageUrl == "about:blank") {
                    return
                }
                cancelPendingExtraction(session)
                session.loadGeneration += 1
                session.pollingGeneration = -1
                session.heldHttpError = null
                session.challengeFirstSeenAtMs = null

                if (!pageUrl.isNullOrEmpty()) {
                    try {
                        HiddenWebViewSupport.validateSameOrigin(pageUrl, session.allowedOrigin)
                        session.topFrameUrl = pageUrl
                    } catch (err: IllegalArgumentException) {
                        failSession(
                            session,
                            err.message ?: "fetchViaWebview: cross-origin URL is not allowed",
                        )
                    }
                }
            }

            override fun onPageFinished(view: WebView?, pageUrl: String?) {
                if (session.settled || pageUrl == "about:blank" || session.loadGeneration <= 0) {
                    return
                }
                if (session.pollingGeneration == session.loadGeneration) {
                    return
                }
                session.pollingGeneration = session.loadGeneration
                pollReadiness(session, session.loadGeneration)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (session.settled || !request.isForMainFrame) {
                    return
                }
                val message = error.description?.toString()?.takeIf { it.isNotBlank() }
                    ?: "fetchViaWebview: WebView error"
                failSession(session, message)
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                if (session.settled || session.waitForSelector != null || !request.isForMainFrame) {
                    return
                }
                val statusCode = errorResponse.statusCode
                if (statusCode < 400) {
                    return
                }
                val message = HiddenWebViewSupport.formatHttpErrorMessage(
                    statusCode,
                    errorResponse.reasonPhrase,
                )
                if (HiddenWebViewSupport.isPossibleSiteCheckStatus(statusCode)) {
                    session.heldHttpError = message
                } else {
                    failSession(session, message)
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                session.rendererGone = true
                failSession(session, "fetchViaWebview: WebView renderer process terminated")
                return true
            }
        }

        val timeoutRunnable = Runnable {
            failSession(session, "fetchViaWebview: timed out waiting for page")
        }
        session.timeoutRunnable = timeoutRunnable
        mainHandler.postDelayed(timeoutRunnable, timeoutMs)

        try {
            webView.loadUrl(validatedUrl)
        } catch (err: Throwable) {
            failSession(session, err.message ?: "fetchViaWebview: failed to load URL")
        }
    }

    private fun pollReadiness(session: ActiveSession, expectedGeneration: Int) {
        if (session.settled || session.loadGeneration != expectedGeneration) {
            return
        }
        val probeScript = HiddenWebViewSupport.buildReadinessProbeScript(session.waitForSelector)
        try {
            session.webView.evaluateJavascript(probeScript) { rawResult ->
                if (session.settled || session.loadGeneration != expectedGeneration) {
                    return@evaluateJavascript
                }
                val parsed = parseEvalJsonObject(rawResult)
                when (parsed?.optString("status")) {
                    "loading" -> {
                        schedulePoll(
                            session,
                            expectedGeneration,
                            HiddenWebViewSupport.LOADING_POLL_INTERVAL_MS,
                        )
                    }
                    "waiting" -> {
                        session.challengeFirstSeenAtMs = null
                        if (SystemClock.elapsedRealtime() >= session.extractionDeadlineMs) {
                            captureSnapshot(
                                session,
                                ok = false,
                                expectedGeneration,
                                challengeDetected = false,
                            )
                        } else {
                            schedulePoll(
                                session,
                                expectedGeneration,
                                HiddenWebViewSupport.SELECTOR_POLL_INTERVAL_MS,
                            )
                        }
                    }
                    "challenge" -> {
                        val now = SystemClock.elapsedRealtime()
                        val firstSeen = session.challengeFirstSeenAtMs ?: now.also {
                            session.challengeFirstSeenAtMs = it
                        }
                        if (
                            HiddenWebViewSupport.shouldShortCircuitChallenge(
                                firstSeen,
                                now,
                                session.extractionDeadlineMs,
                            )
                        ) {
                            captureSnapshot(
                                session,
                                ok = false,
                                expectedGeneration,
                                challengeDetected = true,
                            )
                        } else {
                            schedulePoll(
                                session,
                                expectedGeneration,
                                HiddenWebViewSupport.SELECTOR_POLL_INTERVAL_MS,
                            )
                        }
                    }
                    "ready" -> {
                        session.challengeFirstSeenAtMs = null
                        if (session.settleMs <= 0L) {
                            captureSnapshot(
                                session,
                                ok = true,
                                expectedGeneration,
                                challengeDetected = false,
                            )
                        } else {
                            val settleRunnable = Runnable {
                                session.pendingSettleRunnable = null
                                captureSnapshot(
                                    session,
                                    ok = true,
                                    expectedGeneration,
                                    challengeDetected = false,
                                )
                            }
                            session.pendingSettleRunnable = settleRunnable
                            mainHandler.postDelayed(settleRunnable, session.settleMs)
                        }
                    }
                    "error" -> {
                        val message = parsed.optString("message")
                            .ifBlank { "fetchViaWebview: extraction failed" }
                        failSession(session, message)
                    }
                    else -> {
                        if (SystemClock.elapsedRealtime() >= session.extractionDeadlineMs) {
                            failSession(session, "fetchViaWebview: extraction failed")
                        } else {
                            schedulePoll(
                                session,
                                expectedGeneration,
                                HiddenWebViewSupport.LOADING_POLL_INTERVAL_MS,
                            )
                        }
                    }
                }
            }
        } catch (err: Throwable) {
            failSession(session, err.message ?: "fetchViaWebview: extraction failed")
        }
    }

    private fun schedulePoll(session: ActiveSession, expectedGeneration: Int, delayMs: Long) {
        session.pendingPollRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            session.pendingPollRunnable = null
            pollReadiness(session, expectedGeneration)
        }
        session.pendingPollRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun captureSnapshot(
        session: ActiveSession,
        ok: Boolean,
        expectedGeneration: Int,
        challengeDetected: Boolean = false,
    ) {
        if (session.settled || session.loadGeneration != expectedGeneration) {
            return
        }
        try {
            session.webView.evaluateJavascript(
                HiddenWebViewSupport.SNAPSHOT_EXTRACTOR_SCRIPT,
            ) { rawResult ->
                if (session.settled || session.loadGeneration != expectedGeneration) {
                    return@evaluateJavascript
                }
                val parsed = parseEvalJsonObject(rawResult)
                when (parsed?.optString("status")) {
                    "snapshot" -> {
                        val reportedUrl = parsed.optString("url").ifBlank { session.topFrameUrl }
                        val finalUrl = try {
                            HiddenWebViewSupport.validateSameOrigin(
                                reportedUrl,
                                session.allowedOrigin,
                            )
                        } catch (err: IllegalArgumentException) {
                            failSession(
                                session,
                                err.message ?: "fetchViaWebview: cross-origin URL is not allowed",
                            )
                            return@evaluateJavascript
                        }

                        try {
                            CookieManager.getInstance().flush()
                        } catch (_: Throwable) {
                            // Ignore flush errors on devices without a working CookieManager.
                        }

                        val result = mutableMapOf<String, Any?>(
                            "ok" to ok,
                            "url" to finalUrl,
                            "html" to parsed.optString("html"),
                            "title" to parsed.optString("title"),
                        )
                        if (challengeDetected) {
                            result["challengeDetected"] = true
                        }
                        session.heldHttpError?.let { result["heldHttpError"] = it }

                        resolveSession(session, result)
                    }
                    "error" -> {
                        val message = parsed.optString("message")
                            .ifBlank { "fetchViaWebview: extraction failed" }
                        failSession(session, message)
                    }
                    else -> failSession(session, "fetchViaWebview: extraction failed")
                }
            }
        } catch (err: Throwable) {
            failSession(session, err.message ?: "fetchViaWebview: extraction failed")
        }
    }

    private fun parseEvalJsonObject(rawResult: String?): JSONObject? {
        if (rawResult.isNullOrBlank() || rawResult == "null") {
            return null
        }
        return try {
            when (val value = JSONTokener(rawResult).nextValue()) {
                is JSONObject -> value
                is String -> {
                    val trimmed = value.trim()
                    if (trimmed.startsWith("{")) JSONObject(trimmed) else null
                }
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun cancelPendingExtraction(session: ActiveSession) {
        session.pendingPollRunnable?.let { mainHandler.removeCallbacks(it) }
        session.pendingPollRunnable = null
        session.pendingSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        session.pendingSettleRunnable = null
    }

    private fun cancelIdleEviction() {
        idleEvictRunnable?.let { mainHandler.removeCallbacks(it) }
        idleEvictRunnable = null
    }

    private fun destroyPooledWebView() {
        cancelIdleEviction()
        val pooled = pooledWebView ?: return
        pooledWebView = null
        destroyWebViewAndContainer(pooled.webView, pooled.container)
    }

    private fun destroyWebViewAndContainer(webView: WebView, container: FrameLayout) {
        try {
            webView.stopLoading()
            webView.webViewClient = WebViewClient()
            webView.webChromeClient = null
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
        try {
            (container.parent as? ViewGroup)?.removeView(container)
            container.removeAllViews()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
        try {
            webView.destroy()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
    }

    private fun teardownSession(session: ActiveSession, reuseWebView: Boolean): Boolean {
        if (session.settled) {
            return false
        }
        session.settled = true
        if (activeSession === session) {
            activeSession = null
        }
        cancelPendingExtraction(session)
        session.timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        session.timeoutRunnable = null

        val shouldReuse = reuseWebView && !session.rendererGone && session.contextRef.get() != null
        if (shouldReuse) {
            try {
                // Park at about:blank and call onPause (never pauseTimers, which is process-global).
                session.webView.stopLoading()
                session.webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest,
                    ): Boolean = request.url?.toString() != "about:blank"

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?,
                    ): Boolean {
                        mainHandler.post { destroyPooledWebView() }
                        return true
                    }
                }
                session.webView.webChromeClient = null
                session.webView.loadUrl("about:blank")
                session.webView.onPause()

                destroyPooledWebView()
                pooledWebView = PooledWebView(
                    webView = session.webView,
                    container = session.container,
                    contextRef = session.contextRef,
                    attachedToContentRoot = session.attachedToContentRoot,
                    userAgent = session.userAgent,
                )
                val evict = Runnable { destroyPooledWebView() }
                idleEvictRunnable = evict
                mainHandler.postDelayed(evict, HiddenWebViewSupport.IDLE_WEBVIEW_EVICT_MS)
                return true
            } catch (_: Throwable) {
                destroyPooledWebView()
            }
        }

        destroyWebViewAndContainer(session.webView, session.container)
        return true
    }

    private fun resolveSession(session: ActiveSession, result: Map<String, Any?>) {
        if (!teardownSession(session, reuseWebView = true)) {
            return
        }
        session.promise.resolve(result)
    }

    private fun failSession(session: ActiveSession, message: String) {
        if (!teardownSession(session, reuseWebView = false)) {
            return
        }
        session.promise.reject(ERROR_CODE, message, null)
    }

    private fun cancelActiveSession(requestId: Int?, message: String) {
        val current = activeSession ?: return
        if (requestId != null && current.requestId != requestId) {
            return
        }
        failSession(current, message)
    }

    companion object {
        private const val ERROR_CODE = "E_HIDDEN_WEBVIEW"
    }
}
