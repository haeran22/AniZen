package eu.kanade.tachiyomi.util.subtitles

import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.URI

object SubtitleAutoResolver {

    private val networkHelper: NetworkHelper by lazy { Injekt.get() }

    private val SUB_URL_REGEX = Regex(
        """["']((?:https?:)?//[^"'\s<>]+\.(?:vtt|srt|ass)(?:\?[^"'\s<>]*)?|/[^"'\s<>]+\.(?:vtt|srt|ass)(?:\?[^"'\s<>]*)?)["']""",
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

        // 2. Si no hubo en el m3u8, inspeccionar el HTML/JS del reproductor (video.url o Referer)
        if (discovered.isEmpty()) {
            val embedCandidates = listOfNotNull(
                video.url.takeIf { it.startsWith("http", ignoreCase = true) && it != video.videoUrl },
                headers["Referer"]?.takeIf { it.startsWith("http", ignoreCase = true) },
            ).distinct()

            for (embedUrl in embedCandidates) {
                val found = extractFromEmbedHtml(client, embedUrl, headers)
                if (found.isNotEmpty()) {
                    discovered += found
                    break
                }
            }
        }

        if (discovered.isEmpty()) return@withContext video

        val uniqueTracks = discovered.distinctBy { it.url }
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
