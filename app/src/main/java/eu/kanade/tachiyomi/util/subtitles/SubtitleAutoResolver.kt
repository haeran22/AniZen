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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.Request
import org.json.JSONArray
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

object SubtitleAutoResolver {

    private val networkHelper: NetworkHelper by lazy { Injekt.get() }
    private val context: Context by lazy { Injekt.get() }

    private val SUB_URL_REGEX = Regex(
        """["']((?:https?:)?\\?/\\?/[^"'\s<>]+\.(?:vtt|srt|ass)(?:\?[^"'\s<>]*)?|\\?/[^"'\s<>]+\.(?:vtt|srt|ass)(?:\?[^"'\s<>]*)?)["']""",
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
        if (video.videoUrl.contains(".m3u8", ignoreCase = true) || video.videoUrl.contains("/hls", ignoreCase = true)) {
            discovered += extractFromHlsMaster(client, video.videoUrl, headers)
        }

        // 2. Probar rutas directas derivadas de la propia URL del video (ej. Vimeos /hls2/ -> /vtt/)
        if (discovered.isEmpty()) {
            discovered += probeDerivedVttUrls(client, video.videoUrl, headers)
        }

        val embedCandidates = buildEmbedCandidates(video, headers, source)

        // 3. Inspeccionar el HTML/JS estático (incluyendo scripts packed eval)
        if (discovered.isEmpty()) {
            for (embedUrl in embedCandidates) {
                val found = extractFromEmbedHtml(client, embedUrl, headers)
                if (found.isNotEmpty()) {
                    discovered += found
                    break
                }
            }
        }

        // 4. Sniffer WebView + Extractor de window.player / jwplayer() / <track> DOM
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

        val resolved = discovered.flatMap { StremioSubtitleResolver.resolve(it, headers) }
        val uniqueTracks = deduplicateTracks(client, resolved, headers)

        video.copy(subtitleTracks = uniqueTracks)
    }

    private fun deduplicateTracks(
        client: okhttp3.OkHttpClient,
        tracks: List<Track>,
        headers: Headers,
    ): List<Track> {
        if (tracks.isEmpty()) return emptyList()
        val seenUrls = HashSet<String>()
        val seenFingerprints = HashSet<String>()
        val result = mutableListOf<Track>()

        for (track in tracks) {
            val cleanUrl = track.url.trim()
            if (cleanUrl.isBlank()) continue
            val baseNoQuery = cleanUrl.substringBefore("?").lowercase()
            if (!seenUrls.add(baseNoQuery)) continue

            val fingerprint = fetchSubtitleFingerprint(client, cleanUrl, headers)
            if (fingerprint != null && !seenFingerprints.add(fingerprint)) continue

            result.add(track)
        }
        return result
    }

    private fun fetchSubtitleFingerprint(
        client: okhttp3.OkHttpClient,
        url: String,
        headers: Headers,
    ): String? {
        if (!url.startsWith("http", ignoreCase = true)) return null
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .headers(headers)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val snippet = resp.body.string()
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .take(220)
                snippet.takeIf { it.length >= 20 }
            }
        }.getOrNull()
    }

    private fun probeDerivedVttUrls(
        client: okhttp3.OkHttpClient,
        videoUrl: String,
        headers: Headers,
    ): List<Track> {
        val vimeosMatch = Regex(
            """^(https?://[^/]+)/hls\d*/(?:pg/)?(\d+/\d+)/([a-zA-Z0-9]+)(?:_|/|\.)""",
            RegexOption.IGNORE_CASE,
        ).find(videoUrl) ?: return emptyList()

        val host = vimeosMatch.groupValues[1]
        val shardPath = vimeosMatch.groupValues[2]
        val fileId = vimeosMatch.groupValues[3]

        val langGroups = listOf(
            "Español" to listOf("spa", "esp", "es", "lat"),
            "English" to listOf("eng", "en"),
            "Português" to listOf("por", "pt"),
            "Français" to listOf("fre", "fra", "fr"),
        )

        val found = mutableListOf<Track>()
        val seenSnippets = HashSet<String>()

        for ((label, suffixes) in langGroups) {
            for (suffix in suffixes) {
                val candidateUrl = "$host/vtt/$shardPath/${fileId}_$suffix.vtt"
                val snippet = runCatching {
                    val req = Request.Builder()
                        .url(candidateUrl)
                        .headers(headers)
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val body = resp.body.string()
                        if (body.contains("WEBVTT", ignoreCase = true) || body.contains("-->")) {
                            body.replace(Regex("\\s+"), " ").trim().take(220)
                        } else {
                            null
                        }
                    }
                }.getOrNull()

                if (!snippet.isNullOrBlank()) {
                    if (seenSnippets.add(snippet)) {
                        found.add(Track(candidateUrl, label))
                    }
                    break
                }
            }
        }
        return found
    }

    private fun buildEmbedCandidates(
        video: Video,
        headers: Headers,
        source: AnimeSource?,
    ): List<String> {
        val candidates = mutableListOf<String>()

        fun addCandidate(raw: String?) {
            val url = raw?.trim().orEmpty()
            if (url.startsWith("http", ignoreCase = true) && url != video.videoUrl) {
                candidates.add(url)
            }
        }

        val referer = headers["Referer"]
        val origin = headers["Origin"]
        val sourceName = source?.name.orEmpty()

        val allText = listOfNotNull(video.url, video.videoUrl, referer, origin, sourceName).joinToString(" ")
        val isVimeosOrLaMovie = allText.contains("vimeos.net", ignoreCase = true) ||
            allText.contains("lamovie", ignoreCase = true) ||
            allText.contains("la.movie", ignoreCase = true)

        if (isVimeosOrLaMovie) {
            val embedMatch = Regex("""https?://[^/\s"']+/embed-[a-zA-Z0-9]+\.html(?:\?[^"'\s]*)?""").find(allText)
            if (embedMatch != null) {
                addCandidate(embedMatch.value)
            } else {
                val frParam = Regex("""[?&]fr=([a-zA-Z0-9]{8,20})""").find(video.videoUrl)?.groupValues?.getOrNull(1)
                val pathId = Regex("""/\d+/([a-zA-Z0-9]{8,20})(?:_|/|\.|$|\?)""").find(video.videoUrl)?.groupValues?.getOrNull(1)
                val genericId = Regex("""/(?:hls\d*|v|e|embed)/(?:[^/]+/)*([a-zA-Z0-9]{8,20})(?:_|/|\.|$|\?)""").find(video.videoUrl)?.groupValues?.getOrNull(1)
                val fileId = frParam ?: pathId ?: genericId
                if (!fileId.isNullOrBlank()) {
                    addCandidate("https://vimeos.net/embed-$fileId.html")
                }
            }
        }

        addCandidate(video.url)

        if (!referer.isNullOrBlank()) {
            val path = runCatching { URI(referer).path.orEmpty() }.getOrDefault("")
            if (path.length > 1) {
                addCandidate(referer)
            }
        }

        return candidates.distinct()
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
            val reqHeaders = if (embedUrl.contains("vimeos.net", ignoreCase = true) && headers["Referer"] == null) {
                headers.newBuilder().add("Referer", "https://la.movie/").build()
            } else {
                headers
            }
            val req = Request.Builder().url(embedUrl).headers(reqHeaders).build()
            val html = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body.string()
            }

            val unpacked = unpackJs(html)
            val searchable = if (unpacked.isNotBlank()) "$html\n$unpacked" else html

            SUB_URL_REGEX.findAll(searchable)
                .mapNotNull { match ->
                    val raw = match.groupValues.getOrNull(1)?.replace("\\/", "/") ?: return@mapNotNull null
                    val fullUrl = resolveUrl(embedUrl, raw)
                    val label = guessLabelFromUrl(fullUrl)
                    Track(fullUrl, label)
                }
                .toList()
        }.getOrDefault(emptyList())
    }

    private fun unpackJs(html: String): String {
        val packedRegex = Regex(
            """eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('(.*?)',\s*(\d+),\s*(\d+),\s*'([^']+)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val out = StringBuilder()
        for (match in packedRegex.findAll(html)) {
            runCatching {
                var p = match.groupValues[1]
                val a = match.groupValues[2].toInt()
                val c = match.groupValues[3].toInt()
                val k = match.groupValues[4].split('|')

                fun encodeBase(num: Int, radix: Int): String {
                    val first = if (num < radix) "" else encodeBase(num / radix, radix)
                    val rem = num % radix
                    val second = if (rem > 35) (rem + 29).toChar().toString() else rem.toString(36)
                    return first + second
                }

                for (i in c - 1 downTo 0) {
                    val word = k.getOrNull(i).orEmpty()
                    if (word.isNotEmpty()) {
                        val token = encodeBase(i, a)
                        p = p.replace(Regex("""\b$token\b"""), word)
                    }
                }
                out.append(p).append('\n')
            }
        }
        return out.toString()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffFromWebView(
        embedUrl: String,
        headers: Headers,
    ): List<Track> = withContext(Dispatchers.Main) {
        val captured = CopyOnWriteArrayList<Track>()
        val firstHitSignal = CompletableDeferred<Unit>()
        val pageDoneSignal = CompletableDeferred<Unit>()
        var webView: WebView? = null

        val jwProbeJs = """
            (function() {
                var out = [];
                var players = [];
                try { if (window.playerInstance) players.push(window.playerInstance); } catch (e) {}
                try { if (window.player) players.push(window.player); } catch (e) {}
                try { if (typeof jwplayer === 'function') players.push(jwplayer()); } catch (e) {}

                for (var idx = 0; idx < players.length; idx++) {
                    var p = players[idx];
                    if (!p || typeof p !== 'object') continue;
                    try {
                        if (typeof p.getPlaylist === 'function') {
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
                        if (typeof p.getCaptionsList === 'function') {
                            var caps = p.getCaptionsList() || [];
                            for (var j = 0; j < caps.length; j++) {
                                var c = caps[j];
                                var cfile = c.id || c.file || c.src || '';
                                if (cfile && cfile !== 'off') out.push({url: cfile, label: c.label || ''});
                            }
                        }
                    } catch (e) {}
                }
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
            withTimeoutOrNull(8000L) {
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
                            firstHitSignal.complete(Unit)
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        fun pollJwPlayer(attempt: Int) {
                            if (pageDoneSignal.isCompleted || attempt > 12) {
                                pageDoneSignal.complete(Unit)
                                return
                            }
                            view?.evaluateJavascript(jwProbeJs) { rawJson ->
                                parseJwTracksJson(rawJson, embedUrl, captured)
                                if (captured.isNotEmpty()) {
                                    firstHitSignal.complete(Unit)
                                    pageDoneSignal.complete(Unit)
                                } else {
                                    view.postDelayed({ pollJwPlayer(attempt + 1) }, 500L)
                                }
                            }
                        }
                        view?.postDelayed({ pollJwPlayer(0) }, 600L)
                    }
                }

                val headerMap = mutableMapOf<String, String>()
                val effectiveReferer = headers["Referer"]
                    ?: if (embedUrl.contains("vimeos.net", ignoreCase = true)) "https://la.movie/" else null
                effectiveReferer?.let { headerMap["Referer"] = it }
                wv.loadUrl(embedUrl, headerMap)

                firstHitSignal.await()
                delay(900L)
            }
        } catch (_: Throwable) {
        } finally {
            webView?.apply {
                stopLoading()
                loadUrl("about:blank")
                destroy()
            }
        }

        captured.distinctBy { it.url.substringBefore("?").lowercase() }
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
            "lat" in clean -> "Español (Latino)"
            "spa" in clean || "esp" in clean || "_es" in clean || ".es." in clean -> "Español"
            "eng" in clean || "_en" in clean || ".en." in clean -> "English"
            "por" in clean || "_pt" in clean || ".pt." in clean -> "Português"
            "fre" in clean || "fra" in clean || "_fr" in clean -> "Français"
            else -> "Subtítulo Detectado"
        }
    }
}
