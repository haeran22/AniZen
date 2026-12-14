package eu.kanade.tachiyomi.network.interceptor

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import android.content.Context
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.system.isOutdated
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.io.IOException
import java.util.concurrent.CountDownLatch

class CloudflareInterceptor(
    private val context: Context,
    private val cookieManager: AndroidCookieJar,
    private val defaultUserAgentProvider: () -> String,
) : WebViewInterceptor(context, defaultUserAgentProvider) {

    private val executor = ContextCompat.getMainExecutor(context)

    override fun shouldIntercept(response: Response): Boolean {
        // ANZ -->
        val isChallenge = response.header("cf-mitigated").equals("challenge", ignoreCase = true)
        val serverHeader = response.header("Server")?.lowercase()
        val isCloudflare = serverHeader != null && (
            serverHeader.contains("cloudflare") ||
                response.header("cf-ray") != null
            ) || response.header("cf-ray") != null
        val isErrorCode = response.code in ERROR_CODES
        return isChallenge || (isErrorCode && isCloudflare)
        // ANZ <--
    }

    override fun intercept(
        chain: Interceptor.Chain,
        request: Request,
        response: Response,
    ): Response {
        // ANZ -->
        val solvedAt = NetworkHelper.lastSolveAtMs
        val justSolved = solvedAt > 0 && (System.currentTimeMillis() - solvedAt) < SOLVE_GRACE_MS
        if (justSolved && cookieManager.get(request.url).any { it.name == "cf_clearance" }) {
            response.close()
            val retried = chain.proceed(request)
            if (!shouldIntercept(retried)) {
                return retried
            }
            retried.close()
        }
        // ANZ <--

        try {
            response.close()
            // ANZ -->
            val oldCookie = cookieManager.get(request.url)
                .firstOrNull { it.name == "cf_clearance" }
            cookieManager.remove(request.url, COOKIE_NAMES, 0)
            android.webkit.CookieManager.getInstance().flush()
            // ANZ <--

            val systemUa = try {
                android.webkit.WebSettings.getDefaultUserAgent(context)
            } catch (e: Exception) {
                request.header("User-Agent") ?: defaultUserAgentProvider()
            }
            val cleanUserAgent = cleanUserAgent(systemUa)

val newRequest = request.newBuilder()
    .header("User-Agent", cleanUserAgent)
    .build()


            resolveWithWebView(newRequest, oldCookie, cleanUserAgent)

            val freshCookies = android.webkit.CookieManager.getInstance()
                .getCookie(newRequest.url.toString())
                .orEmpty()

            if (freshCookies.isNotBlank()) {
                cookieManager.saveFromResponse(
                    newRequest.url,
                    freshCookies.split(";").mapNotNull { okhttp3.Cookie.parse(newRequest.url, it.trim()) },
                )
            }

                       val retryRequest = newRequest.newBuilder()
                .apply {
                    if (freshCookies.isNotBlank()) {
                        header("Cookie", freshCookies)
                    }
                    header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
                    header("Accept-Language", "en-US,en;q=0.9")
                    header("Upgrade-Insecure-Requests", "1")
                    header("Sec-Fetch-Dest", "document")
                    header("Sec-Fetch-Mode", "navigate")
                    header("Sec-Fetch-Site", "none")
                    header("Sec-Fetch-User", "?1")
                }
                .build()

                        val retryResponse = chain.proceed(retryRequest)

            if (retryResponse.code in ERROR_CODES && request.method.equals("GET", ignoreCase = true)) {
                retryResponse.close()
                val htmlBody = fetchHtmlViaWebView(newRequest, cleanUserAgent)
                if (!htmlBody.isNullOrBlank()) {
                    return Response.Builder()
                        .request(retryRequest)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(htmlBody.toResponseBody("text/html; charset=utf-8".toMediaType()))
                        .build()
                }
                throw CloudflareBypassException()
            }

            return retryResponse

        }

        // Because OkHttp's enqueue only handles IOExceptions, wrap the exception so that
        // we don't crash the entire app
        catch (e: CloudflareBypassException) {
            throw IOException(context.stringResource(MR.strings.information_cloudflare_bypass_failure), e)
        } catch (e: Exception) {
            throw IOException(e)
        }
    }

    private fun cleanUserAgent(userAgent: String): String {
        // ANZ -->
        return userAgent
            .replace(ANIYOMI_USER_AGENT_REGEX, "")
            .replace(ANIZEN_USER_AGENT_REGEX, "")
            .replace(TACHIYOMI_USER_AGENT_REGEX, "")
            .replace("; wv", "")
            .trim()
        // ANZ <--
    }

    private fun addClientHints(builder: Request.Builder, userAgent: String) {
        val chromeVersionMatch = CHROME_VERSION_REGEX.find(userAgent)
        val chromeVersion = chromeVersionMatch?.groupValues?.get(1) ?: "131"

        val androidVersion = android.os.Build.VERSION.RELEASE.takeWhile { it.isDigit() }.ifEmpty { "13" }

        builder.header("Sec-CH-UA", "\"Chromium\";v=\"$chromeVersion\", \"Google Chrome\";v=\"$chromeVersion\", \"Not=A?Brand\";v=\"99\"")
        builder.header("Sec-CH-UA-Mobile", "?1")
        builder.header("Sec-CH-UA-Platform", "\"Android\"")
        builder.header("Sec-CH-UA-Platform-Version", "\"$androidVersion.0.0\"")
    }

    private fun resolveWithWebView(originalRequest: Request, oldCookie: Cookie?, cleanUserAgent: String) {
        // We need to lock this thread until the WebView finds the challenge solution url, because
        // OkHttp doesn't support asynchronous interceptors.
        val latch = CountDownLatch(1)

        var webview: WebView? = null
        var attachedToWindow = false
        var parentView: android.view.ViewGroup? = null

        var challengeFound = false
        var solverStarted = false
        var cloudflareBypassed = false
        var isWebViewOutdated = false

        val origRequestUrl = originalRequest.url.toString()
        val headers = parseHeaders(originalRequest.headers)

        executor.execute {
            val activity = ActivityTracker.activeActivity?.get()
            val webViewContext = activity ?: context
            val dm = webViewContext.resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(720)
            val screenH = dm.heightPixels.coerceAtLeast(1280)

            val createdWebView = createWebView(originalRequest, webViewContext).apply {
                val wv = this
                layoutParams = android.view.ViewGroup.LayoutParams(screenW, screenH)
                measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(screenW, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(screenH, android.view.View.MeasureSpec.EXACTLY),
                )
                layout(0, 0, screenW, screenH)

                // ANZ -->
                settings.userAgentString = cleanUserAgent
                android.webkit.CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(wv, true)
                }
                // Render visible to pass Cloudflare Turnstile anti-clickjacking opacity checks
                alpha = 1.0f
                // ANZ <--

                requestFocus()
                onResume()
                resumeTimers()
            }

            webview = createdWebView

            // ANZ -->
            createdWebView.addJavascriptInterface(
                object {
                    @android.webkit.JavascriptInterface
                    fun interactiveBegin() {
                        challengeFound = true
                    }
                },
                "anizen",
            )
            // ANZ <--

if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
    try {
        parentView = activity.findViewById(android.R.id.content) as? android.view.ViewGroup
        createdWebView.alpha = 1.0f
        parentView?.addView(createdWebView, 0, android.view.ViewGroup.LayoutParams(screenW, screenH))
        attachedToWindow = true
    } catch (e: Exception) {
        // Fallback to detached view
    }
}


            createdWebView.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    view.evaluateJavascript(
                        """
                        try {
                            if ('webdriver' in navigator && navigator.webdriver) {
                                Object.defineProperty(navigator, 'webdriver', { get: () => false });
                            }
                            Object.defineProperty(navigator, 'languages', { get: () => ['en-US', 'en'] });
                            Object.defineProperty(navigator, 'plugins', { get: () => [
                                { description: "Portable Document Format", filename: "internal-pdf-viewer", name: "Chromium PDF Viewer" }
                            ] });
                            window.chrome = { runtime: {}, loadTimes: function() {}, csi: function() {} };

                            // Override document focus & visibility
                            Object.defineProperty(document, 'hidden', { get: () => false });
                            Object.defineProperty(document, 'visibilityState', { get: () => 'visible' });
                            Object.defineProperty(document, 'hasFocus', { get: () => () => true });
                            window.hasFocus = () => true;

                            // Listen for Cloudflare interactive challenges
                            window.addEventListener('message', function(e) {
                                if (e.data && (e.data === 'interactiveBegin' || (typeof e.data === 'object' && e.data.event === 'interactiveBegin'))) {
                                    if (window.anizen && window.anizen.interactiveBegin) {
                                        window.anizen.interactiveBegin();
                                    }
                                }
                            });
                        } catch (e) {}
                        """.trimIndent(),
                        null,
                    )
                }

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)

                    fun isCloudFlareBypassed(): Boolean {
                        val wvCookies = android.webkit.CookieManager.getInstance()
                            .getCookie(origRequestUrl)
                            .orEmpty()
                        return wvCookies.contains("cf_clearance=") &&
                            (oldCookie == null || !wvCookies.contains("cf_clearance=${oldCookie.value}"))
                    }

                    fun markBypassedAndFinish() {
                        cloudflareBypassed = true
                        NetworkHelper.lastSolveAtMs = System.currentTimeMillis()
                        NetworkHelper.rememberSolveUa(origRequestUrl.toHttpUrl().host, cleanUserAgent)
                        latch.countDown()
                    }

                    // ANZ -->
                    if (isCloudFlareBypassed()) {
                        markBypassedAndFinish()
                        return
                    }

                    val title = (view.title ?: "").lowercase()
                    if (title.contains("just a moment") ||
                        title.contains("attention required") ||
                        title.contains("un instant") ||
                        title.contains("einen moment") ||
                        title.contains("un momento") ||
                        title.contains("один момент") ||
                        title.contains("un instante") ||
                        title.contains("checking your browser") ||
                        title.contains("security check") ||
                        title.isBlank()
                    ) {
                        challengeFound = true
                    }

                    if (solverStarted) return
                    solverStarted = true

                    CoroutineScope(Dispatchers.Default).launch {
                        for (i in 0 until 4) {
                            if (isCloudFlareBypassed()) {
                                markBypassedAndFinish()
                                return@launch
                            }
                            delay(500)
                        }

                      val primarySolved = withContext(Dispatchers.Main) {
                        CloudflareSolver.solve(view)
                        }
                        if (primarySolved) {
                            for (i in 0 until 8) {
                                if (isCloudFlareBypassed()) {
                                    markBypassedAndFinish()
                                    return@launch
                                }
                                delay(500)
                            }
                        }

                        if (!isCloudFlareBypassed()) {
                            withContext(Dispatchers.Main) {
                                TurnstileAutoClicker.attachTo(view)
                            }
                            for (i in 0 until 20) {
                                if (isCloudFlareBypassed()) {
                                    markBypassedAndFinish()
                                    return@launch
                                }
                                delay(500)
                            }
                        }

                        val pageClear = withContext(Dispatchers.Main) {
                            val t = (view.title ?: "").lowercase()
                            t.isNotBlank() &&
                                !t.contains("just a moment") &&
                                !t.contains("un momento") &&
                                !t.contains("attention required") &&
                                !t.contains("checking your browser")
                        }
 if (isCloudFlareBypassed()) {
    markBypassedAndFinish()
} else {
    latch.countDown()
}


                    }
                }

                override fun onReceivedHttpError( // ANZ
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?,
                ) {
                    if (request?.isForMainFrame == true) {
                        if (errorResponse?.statusCode in ERROR_CODES) {
                            challengeFound = true
                        }
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) {
                        latch.countDown()
                    }
                }
                // ANZ <--
            }

            webview?.loadUrl(origRequestUrl, headers)
        }
        val pollTimer = java.util.Timer()
        pollTimer.schedule(
            object : java.util.TimerTask() {
                override fun run() {
                    val webViewCookies = android.webkit.CookieManager.getInstance()
                        .getCookie(origRequestUrl)
                        .orEmpty()
                    val hasClearance = webViewCookies.contains("cf_clearance=") &&
                        (oldCookie == null || !webViewCookies.contains("cf_clearance=${oldCookie.value}"))

                    if (hasClearance) {
                        cloudflareBypassed = true
                        // ANZ -->
                        NetworkHelper.lastSolveAtMs = System.currentTimeMillis()
                        NetworkHelper.rememberSolveUa(origRequestUrl.toHttpUrl().host, cleanUserAgent)
                        // ANZ <--
                        latch.countDown()
                        pollTimer.cancel()
                        return
                    }

                    executor.execute {
                        webview?.evaluateJavascript(
                            """
                        (function() {
                            try {
                                var href = (document.location && document.location.href) || '';
                                if (href === '' || href === 'about:blank') return 'wait';
                                if (document.readyState !== 'interactive' && document.readyState !== 'complete') return 'wait';
                                var t = (document.title || '').toLowerCase();
                                if (t === '' || t.indexOf('attention required') !== -1 || t.indexOf('access denied') !== -1) return 'wait';
                                if (t.indexOf('just a moment') !== -1 || t.indexOf('un instant') !== -1 ||
                                    t.indexOf('einen moment') !== -1 || t.indexOf('un momento') !== -1 ||
                                    t.indexOf('один момент') !== -1 || t.indexOf('checking your browser') !== -1) return 'wait';
                                if (document.querySelector('#challenge-running, #challenge-stage, #cf-challenge-running, .cf-browser-verification, #turnstile-wrapper, #cf-please-wait, script[src*="challenge-platform"], iframe[src*="https://cloudflare.com"]')) return 'wait';
                                if (!document.body || document.body.children.length === 0) return 'wait';
                                return 'ok';
                            } catch (e) { return 'wait'; }
                        })()
                            """.trimIndent(),
                        ) { state ->
                            if (state == "\"ok\"") {
                                val currentWvCookies = android.webkit.CookieManager.getInstance()
                                    .getCookie(origRequestUrl)
                                    .orEmpty()
                                val solvedWithCookie = currentWvCookies.contains("cf_clearance=") &&
                                    (oldCookie == null || !currentWvCookies.contains("cf_clearance=${oldCookie.value}"))

                                if (solvedWithCookie) {
                                    cloudflareBypassed = true
                                    // ANZ -->
                                    NetworkHelper.lastSolveAtMs = System.currentTimeMillis()
                                    NetworkHelper.rememberSolveUa(origRequestUrl.toHttpUrl().host, cleanUserAgent)
                                    // ANZ <--
                                    latch.countDown()
                                    pollTimer.cancel()
                                }
                            }
                        }
                    }
                }
            },
            1500L,
            1000L,
        )

        try {
            latch.await(45, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            pollTimer.cancel()
        }

        executor.execute {
            if (!cloudflareBypassed) {
                isWebViewOutdated = webview?.isOutdated() == true
            }

            webview?.run {
                TurnstileAutoClicker.detachFrom(this)
                if (attachedToWindow) {
                    try {
                        parentView?.removeView(this)
                    } catch (e: Exception) {}
                }
                stopLoading()
                destroy()
            }
            android.webkit.CookieManager.getInstance().flush()
        }

        // Throw exception if we failed to bypass Cloudflare
        if (!cloudflareBypassed) {
            // Prompt user to update WebView if it seems too outdated
            if (isWebViewOutdated) {
                context.toast(MR.strings.information_webview_outdated, Toast.LENGTH_LONG)
            }

                       throw CloudflareBypassException()
        }
    }

    private fun fetchHtmlViaWebView(request: Request, cleanUserAgent: String): String? {
        val latch = CountDownLatch(1)
        var resultHtml: String? = null
        var webview: WebView? = null
        var attachedToWindow = false
        var parentView: android.view.ViewGroup? = null
        val targetUrl = request.url.toString()
        val headers = parseHeaders(request.headers)

        executor.execute {
            val activity = ActivityTracker.activeActivity?.get()
            val webViewContext = activity ?: context
            val dm = webViewContext.resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(720)
            val screenH = dm.heightPixels.coerceAtLeast(1280)

            val wv = createWebView(request, webViewContext)
            wv.apply {
                layoutParams = android.view.ViewGroup.LayoutParams(screenW, screenH)
                measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(screenW, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(screenH, android.view.View.MeasureSpec.EXACTLY),
                )
                layout(0, 0, screenW, screenH)
                settings.userAgentString = cleanUserAgent
                android.webkit.CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(wv, true)
                }
                alpha = 1.0f
                onResume()
                resumeTimers()
            }
            webview = wv

            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                try {
                    parentView = activity.findViewById(android.R.id.content) as? android.view.ViewGroup
                    parentView?.addView(wv, 0, android.view.ViewGroup.LayoutParams(screenW, screenH))
                    attachedToWindow = true
                } catch (_: Exception) {}
            }

            wv.webViewClient = object : WebViewClient() {
                private var extractScheduled = false

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    if (extractScheduled) return
                    extractScheduled = true

                    CoroutineScope(Dispatchers.Main).launch {
                        for (i in 0 until 30) {
                            val title = (view.title ?: "").lowercase()
                            val isChallenge = title.isBlank() ||
                                title.contains("just a moment") ||
                                title.contains("un momento") ||
                                title.contains("attention required") ||
                                title.contains("checking your browser")

                            if (!isChallenge) {
                                // Esperar a que termine cualquier redirección post-Cloudflare y haya contenido real
                                delay(1500)
                                view.evaluateJavascript(
                                    """
                                    (function() {
                                        if (document.readyState !== 'complete') return null;
                                        if (!document.body || document.body.innerText.trim().length < 200) return null;
                                        return document.documentElement.outerHTML;
                                    })()
                                    """.trimIndent(),
                                ) { raw ->
                                    if (!raw.isNullOrBlank() && raw != "null") {
                                        resultHtml = try {
                                            org.json.JSONTokener(raw).nextValue() as? String
                                        } catch (_: Exception) {
                                            raw.removeSurrounding("\"").replace("\\u003C", "<").replace("\\n", "\n").replace("\\\"", "\"")
                                        }
                                        latch.countDown()
                                    }
                                }
                                // Si aún estaba cargando el body (< 200 chars), el bucle sigue esperando 500ms más
                            }
                            delay(500)
                        }
                        latch.countDown()
                    }

                }
            }

            wv.loadUrl(targetUrl, headers)
        }

        try {
            latch.await(25, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            executor.execute {
                webview?.run {
                    if (attachedToWindow) {
                        try {
                            parentView?.removeView(this)
                        } catch (_: Exception) {}
                    }
                    stopLoading()
                    destroy()
                }
                android.webkit.CookieManager.getInstance().flush()
            }
        }

        return resultHtml
    }
}

private val ERROR_CODES = listOf(403, 503)
private val SERVER_CHECK = arrayOf("cloudflare-nginx", "cloudflare")
private val COOKIE_NAMES = listOf("cf_clearance")

// ANZ -->
private const val SOLVE_GRACE_MS = 90_000L // ANZ
// ANZ <--

private val ANIYOMI_USER_AGENT_REGEX = Regex("\\s+Aniyomi/\\S+", RegexOption.IGNORE_CASE)
private val ANIZEN_USER_AGENT_REGEX = Regex("\\s+AniZen/\\S+", RegexOption.IGNORE_CASE)
private val TACHIYOMI_USER_AGENT_REGEX = Regex("\\s+Tachiyomi/\\S+", RegexOption.IGNORE_CASE)
private val CHROME_VERSION_REGEX = Regex("Chrome/(\\d+)")

private class CloudflareBypassException : Exception()

object ActivityTracker : android.app.Application.ActivityLifecycleCallbacks {
    var activeActivity: java.lang.ref.WeakReference<android.app.Activity>? = null

    override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
    override fun onActivityStarted(activity: android.app.Activity) {}
    override fun onActivityResumed(activity: android.app.Activity) {
        activeActivity = java.lang.ref.WeakReference(activity)
    }
    override fun onActivityPaused(activity: android.app.Activity) {
        if (activeActivity?.get() == activity) {
            activeActivity = null
        }
    }
    override fun onActivityStopped(activity: android.app.Activity) {}
    override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
    override fun onActivityDestroyed(activity: android.app.Activity) {}
}
