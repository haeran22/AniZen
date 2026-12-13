package eu.kanade.tachiyomi.network.interceptor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import kotlin.random.Random

/**
 * Monitors an offscreen/background WebView for Cloudflare Turnstile widgets
 * and dispatches realistic native MotionEvent taps on the verification checkbox
 * once the page finishes loading.
 */
object TurnstileAutoClicker {

    private const val INITIAL_DELAY_MS = 1200L
    private const val POLL_INTERVAL_MS = 900L
    private const val MAX_ATTEMPTS = 12
    private const val MAX_CLICKS = 3
    private const val TAG_KEY_STOPPER = 0x5455524E // "TURN"

    fun attachTo(webView: WebView) {
        // Cancel any previous monitor attached to this WebView instance
        (webView.getTag(TAG_KEY_STOPPER) as? Runnable)?.run()

        val handler = Handler(Looper.getMainLooper())
        var attempts = 0
        var clicksDispatched = 0
        var stopped = false

        val stopRunnable = Runnable {
            stopped = true
            handler.removeCallbacksAndMessages(null)
        }
        webView.setTag(TAG_KEY_STOPPER, stopRunnable)

        fun stop() = stopRunnable.run()

        webView.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    stop()
                }
            },
        )

        val probeRunnable = object : Runnable {
            override fun run() {
                if (stopped || attempts >= MAX_ATTEMPTS || clicksDispatched >= MAX_CLICKS) {
                    stop()
                    return
                }
                attempts++

                // Wait until the main document and subresources finish loading
                if (webView.progress < 100) {
                    handler.postDelayed(this, POLL_INTERVAL_MS)
                    return
                }

                // Locate Turnstile iframe or container in CSS viewport pixels
                val jsProbe = """
                    (function() {
                        try {
                            if (document.readyState !== 'complete') return 'LOADING';
                            var selectors = [
                                'iframe[src*="https://cloudflare.com"]',
                                'iframe[src*="turnstile"]',
                                '.cf-turnstile iframe',
                                '#cf-turnstile iframe',
                                '[data-sitekey] iframe',
                                '.cf-turnstile',
                                '#cf-turnstile'
                            ];
                            for (var i = 0; i < selectors.length; i++) {
                                var el = document.querySelector(selectors[i]);
                                if (el) {
                                    var r = el.getBoundingClientRect();
                                    if (r && r.width > 10 && r.height > 10) {
                                        return r.left + ',' + r.top + ',' + r.width + ',' + r.height;
                                    }
                                }
                            }
                        } catch (e) {}
                        return '';
                    })();
                """.trimIndent()

                webView.evaluateJavascript(jsProbe) { rawResult ->
                    if (stopped) return@evaluateJavascript

                    val cleaned = rawResult?.trim('"')?.trim().orEmpty()
                    if (cleaned.isNotEmpty() && cleaned != "null" && cleaned != "LOADING") {
                        val parts = cleaned.split(',')
                        if (parts.size == 4) {
                            val left = parts[0].toFloatOrNull()
                            val top = parts[1].toFloatOrNull()
                            val width = parts[2].toFloatOrNull()
                            val height = parts[3].toFloatOrNull()

                            if (left != null && top != null && width != null && height != null) {
                                // Convert CSS viewport coordinates to WebView physical pixels
                                val scale = webView.resources.displayMetrics.density
                                val checkboxOffsetPx = 28f * scale
                                val jitterX = Random.nextFloat() * 6f - 3f
                                val jitterY = Random.nextFloat() * 6f - 3f

                                val tapX = ((left * scale) + checkboxOffsetPx + jitterX)
                                    .coerceIn(1f, (webView.width - 1).coerceAtLeast(1).toFloat())
                                val tapY = (((top + height / 2f) * scale) + jitterY)
                                    .coerceIn(1f, (webView.height - 1).coerceAtLeast(1).toFloat())

                                dispatchNativeTap(webView, handler, tapX, tapY)
                                clicksDispatched++
                            }
                        }
                    }

                    if (!stopped && attempts < MAX_ATTEMPTS && clicksDispatched < MAX_CLICKS) {
                        handler.postDelayed(this, POLL_INTERVAL_MS)
                    } else {
                        stop()
                    }
                }
            }
        }

        handler.postDelayed(probeRunnable, INITIAL_DELAY_MS)
    }

    private fun dispatchNativeTap(
        webView: WebView,
        handler: Handler,
        x: Float,
        y: Float,
    ) {
        val downTime = SystemClock.uptimeMillis()
        val downEvent = MotionEvent.obtain(
            downTime,
            downTime,
            MotionEvent.ACTION_DOWN,
            x,
            y,
            0,
        )
        webView.dispatchTouchEvent(downEvent)
        downEvent.recycle()

        // Human-like tap duration (45–85 ms) before ACTION_UP
        val holdDelay = Random.nextLong(45L, 86L)
        handler.postDelayed(
            {
                val eventTime = SystemClock.uptimeMillis()
                val upEvent = MotionEvent.obtain(
                    downTime,
                    eventTime,
                    MotionEvent.ACTION_UP,
                    x,
                    y,
                    0,
                )
                webView.dispatchTouchEvent(upEvent)
                upEvent.recycle()
            },
            holdDelay,
        )
    }
}
