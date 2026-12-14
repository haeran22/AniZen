package eu.kanade.tachiyomi.network.interceptor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import kotlin.random.Random

object TurnstileAutoClicker {

    private const val INITIAL_DELAY_MS = 1000L
    private const val POLL_INTERVAL_MS = 850L
    private const val MAX_ATTEMPTS = 14
    private const val MAX_CLICKS = 3
    private const val TAG_KEY_STOPPER = 0x5455524E // "TURN"

    fun detachFrom(webView: WebView?) {
        (webView?.getTag(TAG_KEY_STOPPER) as? Runnable)?.run()
    }

    fun attachTo(webView: WebView) {
        detachFrom(webView)

        // Ensure offscreen WebView has non-zero layout bounds so touch events hit valid coordinates
        if (webView.width <= 0 || webView.height <= 0) {
            val dm = webView.resources.displayMetrics
            val w = dm.widthPixels.coerceAtLeast(1080)
            val h = dm.heightPixels.coerceAtLeast(1920)
            webView.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            webView.layout(0, 0, w, h)
        }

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

                if (webView.progress < 100) {
                    handler.postDelayed(this, POLL_INTERVAL_MS)
                    return
                }

                val jsProbe = """
                    (function() {
                        try {
                            if (document.readyState !== 'complete') return 'LOADING';
                            var tokenInput = document.querySelector('input[name="cf-turnstile-response"]');
                            if (tokenInput && tokenInput.value && tokenInput.value.length > 10) {
                                return 'SOLVED';
                            }
                            var selectors = [
                                'iframe[src*="challenges."]',
                                'iframe[src*="turnstile"]',
                                'div[id^="cf-chl-widget"] iframe',
                                'div[id^="cf-chl-widget"]',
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
                                    if ((!r || r.width <= 10 || r.height <= 10) && el.parentElement) {
                                        r = el.parentElement.getBoundingClientRect();
                                    }
                                    if (r && r.width > 10 && r.height > 10) {
                                        return r.left + ',' + r.top + ',' + r.width + ',' + r.height;
                                    }
                                }
                            }
                        } catch (e) {}
                        return '';
                    })();
                """.trimIndent()

                runCatching {
                    webView.evaluateJavascript(jsProbe) { rawResult ->
                        if (stopped) return@evaluateJavascript

                        val cleaned = rawResult?.trim('"')?.trim().orEmpty()
                        if (cleaned == "SOLVED") {
                            stop()
                            return@evaluateJavascript
                        }

                        if (cleaned.isNotEmpty() && cleaned != "null" && cleaned != "LOADING") {
                            val parts = cleaned.split(',')
                            if (parts.size == 4) {
                                val left = parts[0].toFloatOrNull()
                                val top = parts[1].toFloatOrNull()
                                val width = parts[2].toFloatOrNull()
                                val height = parts[3].toFloatOrNull()

                                if (left != null && top != null && width != null && height != null) {
                                    val scale = webView.resources.displayMetrics.density
                                    val checkboxOffsetPx = 28f * scale
                                    val jitterX = Random.nextFloat() * 6f - 3f
                                    val jitterY = Random.nextFloat() * 6f - 3f

                                    val maxW = (webView.width - 1).coerceAtLeast(1).toFloat()
                                    val maxH = (webView.height - 1).coerceAtLeast(1).toFloat()

                                    val tapX = ((left * scale) + checkboxOffsetPx + jitterX).coerceIn(1f, maxW)
                                    val tapY = (((top + height / 2f) * scale) + jitterY).coerceIn(1f, maxH)

                                    dispatchNativeTap(webView, handler, tapX, tapY) { stopped }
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
                }.onFailure {
                    stop()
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
        isStopped: () -> Boolean,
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
        runCatching { webView.dispatchTouchEvent(downEvent) }
        downEvent.recycle()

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
                if (!isStopped()) {
                    runCatching { webView.dispatchTouchEvent(upEvent) }
                }
                upEvent.recycle()
            },
            holdDelay,
        )
    }
}
