package eu.kanade.tachiyomi.util.subtitles

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.Request
import org.json.JSONArray
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

object SubtitleAutoResolver {

    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val context: Context by lazy { Injekt.get() }

    private val SUB_URL_REGEX = Regex(
        """["']((?:https?:)?//[^"'\s<>]+\.(?:vtt|srt|ass)(?:\?[^"'\s<>]*)?|/[^"'\s<>]+\.(?:vtt|srt|ass)(?:\?[^"'\s<>]*)?)["']""",
        RegexOption.IGNORE_CASE,
    )

    private val SUB_EXT_REGEX = Regex(
        """\.(?:vtt|srt|ass)(?:$|\?|#)""",
        RegexOption.IGNORE_CASE,
    )

    suspend fun enrich(video: Video, source: AnimeSource? = null): Video = withContext(Dispatchers.IO) {
        val existingTracks = video.subtitleTracks.flatMap { StremioSubtitleResolver.resolve(it, video.headers) }
        if (existingTracks.isNotEmpty()) {
            return@withContext if (existingTracks != video.subtitleTracks) {
                video.copy(subtitleTracks = existingTracks)
            } else {
                video
            }
        }

        val client = (source as? AnimeHttpSource)?.client ?: networkHelper.client
        val headers = buildHeaders(video, source)
        val discovered = mutableListOf<Track>()

        // 1. Buscar subtítulos declarados dentro del manifiesto maestro .m3u8
        if (video.videoUrl.contains(".m3u8", ignoreCase = true) || video.videoUrl.contains("/hls/", ignoreCase = true)) {
            discovered += extractFromHlsMaster(client, video.videoUrl, headers)
        }

        val embedCandidates = listOfNotNull(
            video.url.takeIf { it.startsWith("http", ignoreCase = true) && it != video.videoUrl },
            headers["Referer"]?.takeIf { it.startsWith("http", ignoreCase = true) },
        ).distinct()

        // 2. Inspeccionar el HTML/JS estático del reproductor (video.url o Referer)
        if (discovered.isEmpty()) {
            for (embedUrl in embedCandidates) {
                val found = extractFromEmbedHtml(client, embedUrl, headers)
                if (found.isNotEmpty()) {
                    discovered += found
                    break
                }
            }
        }

        // 3. Sniffer WebView + Extractor de JW Player / <track> DOM
        if (discovered.isEmpty() && embedCandidates.isNotEmpty()) {
            for (embedUrl in embedCandidates) {
                val found = sniffFromWebView(embedUrl, headers)
                if (found.isNotEmpty()) {
                    discovered += found
                    break
                }
            }
        }

        if (discovered.isEmpty()) return@withContext video

        val uniqueTracks = discovered
            .distinctBy { it.url }
            .flatMap { StremioSubtitleResolver.resolve(it, headers) }

        video.copy(subtitleTracks = uniqueTracks)
    }

    private fun buildHeaders(video: Video, source: AnimeSource?): Headers {
        val builder = (video.headers ?: (source as? AnimeHttpSource)?.headers ?: Headers.headersOf()).newBuilder()
        if (builder["User-Agent"] == null) {
            builder.add("User-Agent", networkHelper.defaultUserAgentProvider())
        }
        return builder.build()
    }

    private fun extractFromHlsMaster(
        client: okhttp3.OkHttpClient,
        m3u8Url: String,
        headers: Headers,
    ): List<Track> {
        return runCatching {
            val req = Request.Builder().url(m3u8Url).headers(headers).build()
            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body.string()
            }

            if (!body.contains("TYPE=SUBTITLES", ignoreCase = true)) return emptyList()

            body.lines()
                .filter { it.trim().startsWith("#EXT-X-MEDIA") && it.contains("TYPE=SUBTITLES", ignoreCase = true) }
                .mapNotNull { line ->
                    val rawUri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.getOrNull(1) ?: return@mapNotNull null
                    val name = Regex("""NAME="([^"]+)"""").find(line)?.groupValues?.getOrNull(1)
                    val lang = Regex("""LANGUAGE="([^"]+)"""").find(line)?.groupValues?.getOrNull(1)
                    val label = listOfNotNull(name, lang).distinct().joinToString(" - ").ifBlank { "Subtítulo HLS" }
                    val resolvedUrl = resolveUrl(m3u8Url, rawUri)
                    Track(resolvedUrl, label)
                }
        }.getOrDefault(emptyList())
    }

    private fun extractFromEmbedHtml(
        client: okhttp3.OkHttpClient,
        embedUrl: String,
        headers: Headers,
    ): List<Track> {
        return runCatching {
            val req = Request.Builder().url(embedUrl).headers(headers).build()
            val html = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body.string()
            }

            SUB_URL_REGEX.findAll(html)
                .mapNotNull { match ->
                    val raw = match.groupValues.getOrNull(1)?.replace("\\/", "/") ?: return@mapNotNull null
                    val fullUrl = resolveUrl(embedUrl, raw)
                    val label = guessLabelFromUrl(fullUrl)
                    Track(fullUrl, label)
                }
                .toList()
        }.getOrDefault(emptyList())
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffFromWebView(
        embedUrl: String,
        headers: Headers,
    ): List<Track> = withContext(Dispatchers.Main) {
        val captured = CopyOnWriteArrayList<Track>()
        var webView: WebView? = null

        val jwProbeJs = """
            (function() {
                var out = [];
                try {
                    if (typeof jwplayer === 'function') {
                        var p = jwplayer();
                        if (p && typeof p.getPlaylist === 'function') {
                            var pl = p.getPlaylist();
                            if (pl && pl.length > 0) {
                                var tracks = pl[0].tracks || pl[0].captions || [];
                                for (var i = 0; i < tracks.length; i++) {
                                    var t = tracks[i];
                                    var kind = (t.kind || '').toLowerCase();
                                    if (!kind || kind === 'captions' || kind === 'subtitles') {
                                        var file = t.file || t.src || '';
                                        if (file) out.push({url: file, label: t.label || t.name || ''});
                                    }
                                }
                            }
                        }
                        if (p && typeof p.getCaptionsList === 'function') {
                            var caps = p.getCaptionsList() || [];
                            for (var j = 0; j < caps.length; j++) {
                                var c = caps[j];
                                var cfile = c.id || c.file || c.src || '';
                                if (cfile && cfile !== 'off') out.push({url: cfile, label: c.label || ''});
                            }
                        }
                    }
                } catch (e) {}
                try {
                    var domTracks = document.querySelectorAll('track');
                    for (var k = 0; k < domTracks.length; k++) {
                        var dt = domTracks[k];
                        if (dt.src) out.push({url: dt.src, label: dt.label || dt.srclang || ''});
                    }
                } catch (e) {}
                try {
                    var v = document.querySelector('video');
                    if (v && v.play) v.play().catch(function(){});
                } catch (e) {}
                return JSON.stringify(out);
            })();
        """.trimIndent()

        try {
            withTimeoutOrNull(7000L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val wv = WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        headers["User-Agent"]?.let { settings.userAgentString = it }
                    }
                    webView = wv

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString().orEmpty()
                            if (reqUrl.isNotBlank() && SUB_EXT_REGEX.containsMatchIn(reqUrl)) {
                                captured.add(Track(reqUrl, guessLabelFromUrl(reqUrl)))
                                if (cont.isActive) cont.resume(Unit)
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            fun pollJwPlayer(attempt: Int) {
                                if (captured.isNotEmpty() || attempt > 10) {
                                    if (cont.isActive) cont.resume(Unit)
                                    return
                                }
                                view?.evaluateJavascript(jwProbeJs) { rawJson ->
                                    parseJwTracksJson(rawJson, embedUrl, captured)
                                    if (captured.isNotEmpty()) {
                                        if (cont.isActive) cont.resume(Unit)
                                    } else {
                                        view.postDelayed({ pollJwPlayer(attempt + 1) }, 500L)
                                    }
                                }
                            }
                            view?.postDelayed({ pollJwPlayer(0) }, 600L)
                        }
                    }

                    val headerMap = mutableMapOf<String, String>()
                    headers["Referer"]?.let { headerMap["Referer"] = it }
                    wv.loadUrl(embedUrl, headerMap)
                }
                delay(250L)
            }
        } catch (_: Throwable) {
        } finally {
            webView?.apply {
                stopLoading()
                loadUrl("about:blank")
                destroy()
            }
        }

        captured.distinctBy { it.url }
    }

    private fun parseJwTracksJson(
        rawJson: String?,
        baseUrl: String,
        target: MutableList<Track>,
    ) {
        if (rawJson.isNullOrBlank() || rawJson == "null") return
        runCatching {
            val unescaped = org.json.JSONTokener(rawJson).nextValue() as? String ?: return
            val array = JSONArray(unescaped)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val rawUrl = obj.optString("url").trim()
                if (rawUrl.isBlank() || rawUrl.startsWith("blob:")) continue
                val fullUrl = resolveUrl(baseUrl, rawUrl)
                val label = obj.optString("label").trim().ifBlank { guessLabelFromUrl(fullUrl) }
                target.add(Track(fullUrl, label))
            }
        }
    }

    private fun resolveUrl(baseUrl: String, relativeOrFull: String): String {
        return when {
            relativeOrFull.startsWith("http://", ignoreCase = true) ||
                relativeOrFull.startsWith("https://", ignoreCase = true) -> relativeOrFull
            relativeOrFull.startsWith("//") -> "https:$relativeOrFull"
            else -> runCatching { URI(baseUrl).resolve(relativeOrFull).toString() }.getOrDefault(relativeOrFull)
        }
    }

    private fun guessLabelFromUrl(url: String): String {
        val clean = url.substringBefore("?").substringAfterLast('/').lowercase()
        return when {
            "spa" in clean || "esp" in clean || "_es" in clean || ".es." in clean || "lat" in clean -> "Español"
            "eng" in clean || "_en" in clean || ".en." in clean -> "English"
            "por" in clean || "_pt" in clean || ".pt." in clean -> "Português"
            "fre" in clean || "fra" in clean || "_fr" in clean -> "Français"
            else -> "Subtítulo Detectado"
        }
    }
}
SubtitleAutoResolver.txt
Mostrando SubtitleAutoResolver.txt.
