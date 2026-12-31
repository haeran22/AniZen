package eu.kanade.tachiyomi.data.download

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.StatFs
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.Level
import com.arthenica.ffmpegkit.LogCallback
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StatisticsCallback
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.torrentServer.service.TorrentServerService
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.torrentServer.TorrentServerApi
import eu.kanade.tachiyomi.torrentServer.TorrentServerUtils
import eu.kanade.tachiyomi.ui.player.loader.EpisodeLoader
import eu.kanade.tachiyomi.ui.player.loader.HosterLoader
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.toFFmpegString
import eu.kanade.tachiyomi.util.subtitles.StremioSubtitleResolver
import eu.kanade.tachiyomi.util.system.activeNetworkState
import eu.kanade.tachiyomi.util.system.copyToClipboard
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.Request
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.episode.model.Episode
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.LongAdder
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

/**
 * Pro-Level Downloader matching 1DM+ Architecture.
 * Features: FilesDir Sandbox, Startup Truncation, Micro-Chunk Queueing, Jittered Exponential Backoff.
 */
class Downloader(
    private val context: Context,
    private val provider: DownloadProvider,
    private val cache: DownloadCache,
    private val sourceManager: SourceManager = Injekt.get(),
    private val networkHelper: eu.kanade.tachiyomi.network.NetworkHelper = Injekt.get(),
) {

    private val preferences: DownloadPreferences by injectLazy()
    private val store = DownloadStore(context)
    private val _queueState = MutableStateFlow<List<Download>>(emptyList())
    val queueState = _queueState.asStateFlow()

    private val memorySemaphore = Semaphore(12)
    private val ffmpegMutex = kotlinx.coroutines.sync.Mutex()
    private val notifier by lazy { DownloadNotifier(context) }
    private val downloadDispatcher = java.util.concurrent.Executors.newCachedThreadPool().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + downloadDispatcher)

    private var downloaderJob: Job? = null
    private val activeDownloads = java.util.concurrent.ConcurrentHashMap<Long, Job>()

    private val _isRunningFlow = MutableStateFlow(false)
    val isRunningFlow = _isRunningFlow.asStateFlow()

    val isRunning: Boolean
        get() = _isRunningFlow.value

    val isLocalPhase: Boolean
        get() = activeDownloads.keys.isNotEmpty() &&
            activeDownloads.keys.all { id ->
                val download = queueState.value.find { it.episode.id == id }
                download?.status == Download.State.MERGING ||
                    download?.status == Download.State.DECRYPTING ||
                    download?.status == Download.State.FINALIZING
            }

    init {
        launchIO {
            sourceManager.isInitialized.first { it }
            val downloads = store.restore()
            addAllToQueue(downloads)
            sweepOrphanedFiles(downloads) // Fire the janitor on startup
        }
    }

    private fun isLocalFile(file: UniFile): Boolean {
        return file.uri.scheme == "file" || file.filePath != null
    }

    private fun getLocalFile(file: UniFile): File? {
        return when {
            file.uri.scheme == "file" -> File(file.uri.path!!)
            file.filePath != null -> File(file.filePath!!)
            else -> null
        }
    }

    private fun calculateDynamicConcurrency(host: String, sourceId: Long = -1L): Int {
        if (host.contains("animepahe") || host.contains("sibnet") || host.contains("video.sibnet")) return 1

        val rawThreads = if (sourceId > 0L) {
            preferences.effectiveDownloadThreads(sourceId)
        } else {
            preferences.downloadThreads().get()
        }
        val userThreads = rawThreads.coerceAtLeast(1)
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        return if (activityManager?.isLowRamDevice == true) userThreads.coerceIn(1, 4) else userThreads.coerceIn(1, 64)
    }


    fun start(): Boolean {
        if (isRunning || queueState.value.isEmpty()) return false

          _queueState.update {
            it.forEach { download ->
                if (download.status == Download.State.PAUSED ||
                    download.status == Download.State.ERROR ||
                    download.status == Download.State.DOWNLOADING ||
                    download.status == Download.State.MERGING ||
                    download.status == Download.State.DECRYPTING ||
                    download.status == Download.State.FINALIZING
                ) {
                    if (download.status == Download.State.ERROR) {
                        download.video = null
                    }
                    download.status = Download.State.QUEUE
                }
            }
            it
        }


        _isRunningFlow.value = true
        DownloadJob.start(context)
        downloaderJob = scope.launch {
            while (isRunning) {
                // ANZ -->
                // ANZ -->
                val defaultConcurrency = preferences.concurrentDownloads().get().coerceAtLeast(1)
                val maxGlobalConcurrency = (defaultConcurrency * 4).coerceIn(4, 24)

                activeDownloads.entries.removeIf { !it.value.isActive }

                if (activeDownloads.size >= maxGlobalConcurrency) {
                    delay(500)
                    continue
                }

                val download = queueState.value.firstOrNull { candidate ->
                    if (candidate.status != Download.State.QUEUE || activeDownloads.containsKey(candidate.episode.id)) {
                        false
                    } else {
                        val sourceLimit = preferences.effectiveConcurrentDownloads(candidate.source.id).coerceAtLeast(1)
                        val activeForSource = queueState.value.count {
                            activeDownloads.containsKey(it.episode.id) && it.source.id == candidate.source.id
                        }
                        activeForSource < sourceLimit
                    }
                }
                // ANZ <--
                if (download == null) {
                    if (activeDownloads.isEmpty()) break
                    delay(500)
                    continue
                }

                if (isNetworkConstraintFailed()) {
                    stop(getNetworkConstraintErrorString())
                    break
                }

                download.status = Download.State.DOWNLOADING
                notifyProgress(download)

                val job = launch {
                    try {
                        downloadEpisode(download)
                    } catch (e: Exception) {
                        if (e is CancellationException || e.cause is CancellationException) {
                            logcat(LogPriority.INFO) { "Individual download cancelled: ${download.episode.name}" }
                        } else {
                            logcat(LogPriority.ERROR, e)
                            download.status = Download.State.ERROR
                            notifyProgress(download)
                            notifier.onError(e.message)
                        }
                    } finally {
                        activeDownloads.remove(download.episode.id)
                    }
                }
                activeDownloads[download.episode.id] = job

                delay(100)
            }

            _isRunningFlow.value = false
            if (queueState.value.none { it.status == Download.State.QUEUE || it.status == Download.State.DOWNLOADING }) {
                notifier.onComplete()
            } else {
                notifier.onPaused()
            }
            DownloadJob.stop(context)
        }
        return true
    }

    fun stop(reason: String? = null) {
        if (reason != null && isLocalPhase) {
            logcat(LogPriority.INFO) { "Network offline, but keeping downloader running for local phase (merging/decrypting/finalizing)" }
            return
        }
        _isRunningFlow.value = false
        downloaderJob?.cancel()
        downloaderJob = null
        activeDownloads.clear()

        val hasMoreToDownload = queueState.value.any {
            it.status == Download.State.QUEUE ||
                it.status == Download.State.DOWNLOADING ||
                it.status == Download.State.MERGING ||
                it.status == Download.State.DECRYPTING ||
                it.status == Download.State.FINALIZING
        }

        _queueState.update {
            it.forEach { download ->
                if (download.status == Download.State.DOWNLOADING ||
                    download.status == Download.State.QUEUE ||
                    download.status == Download.State.MERGING ||
                    download.status == Download.State.DECRYPTING ||
                    download.status == Download.State.FINALIZING
                ) {
                    download.interruptedState = download.status
                    download.status = Download.State.PAUSED
                    notifier.dismissProgress(download)
                }
            }
            it
        }

        if (reason != null) {
            notifier.onWarning(reason)
        } else if (hasMoreToDownload) {
            notifier.onPaused()
        } else {
            notifier.onComplete()
            notifier.dismissAll()
        }
        DownloadJob.stop(context)
    }

    fun pause() {
        _isRunningFlow.value = false
        downloaderJob?.cancel()
        downloaderJob = null
        activeDownloads.clear()
        _queueState.update {
            it.forEach { download ->
                if (download.status == Download.State.DOWNLOADING ||
                    download.status == Download.State.QUEUE ||
                    download.status == Download.State.MERGING ||
                    download.status == Download.State.DECRYPTING ||
                    download.status == Download.State.FINALIZING
                ) {
                    download.interruptedState = download.status
                    download.status = Download.State.PAUSED
                    notifier.dismissProgress(download)
                }
            }
            it
        }
        notifier.onPaused()
    }

    fun dismissAll() {
        notifier.dismissAll()
    }



    fun updateQueue(downloads: List<Download>) {
        val wasRunning = isRunning

        if (downloads.isEmpty()) {
            clearQueue()
            stop()
            return
        }

        if (wasRunning) {
            pause()
        }

        _queueState.value = downloads
        store.addAll(downloads)

        if (wasRunning) {
            start()
        }
    }

    fun queueEpisodes(anime: Anime, episodes: List<Episode>, autoStart: Boolean, alt: Boolean = false, video: Video? = null) {
        val source = sourceManager.get(anime.source) as? HttpSource ?: return
        val downloads = episodes.map { Download(source, anime, it, alt, video) }
        addAllToQueue(downloads)
        if (autoStart) start()
    }

    fun addAllToQueue(downloads: List<Download>) {
        _queueState.update { current ->
            val new = current.toMutableList()
            downloads.forEach { download ->
                val existing = new.find { it.episode.id == download.episode.id }
                if (existing != null) {
                    if (existing.status == Download.State.PAUSED || existing.status == Download.State.ERROR) {
                        existing.status = Download.State.QUEUE
                    }
                } else {
                    download.status = Download.State.QUEUE
                    new.add(download)
                }
            }
            store.addAll(new)
            new
        }
        start()
    }

        private fun deleteSandboxDir(download: Download) {
        scope.launch {
            try {
                val episodeDirname = provider.getEpisodeDirName(download.episode.name, download.episode.scanlator)
                val sandboxDir = File(context.getExternalFilesDir("downloads"), episodeDirname)
                if (sandboxDir.exists()) {
                    sandboxDir.deleteRecursively()
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Failed to delete sandbox dir for ${download.episode.name}" }
            }
        }
    }

    fun clearQueue() {
        _isRunningFlow.value = false
        downloaderJob?.cancel()
        downloaderJob = null
        activeDownloads.clear()
        val toClean = _queueState.value
        _queueState.update {
            it.forEach { download ->
                download.status = Download.State.NOT_DOWNLOADED
                download.clearProgress()
                notifier.dismissProgress(download)
            }
            store.clear()
            emptyList()
        }
        toClean.forEach { deleteSandboxDir(it) }
        notifier.dismissProgress()
        notifier.dismissAll()
        stop()
    }

       fun removeFromQueue(anime: Anime) {
        val activeIds = activeDownloads.keys.toList()
        val toRemove = queueState.value.filter { it.anime.id == anime.id }
        toRemove.forEach {
            if (it.episode.id in activeIds) {
                activeDownloads[it.episode.id]?.cancel()
                activeDownloads.remove(it.episode.id)
            }
            it.status = Download.State.NOT_DOWNLOADED
            it.clearProgress()
            notifier.dismissProgress(it)
            deleteSandboxDir(it)
        }
        _queueState.update { current ->
            val new = current.filterNot { it.anime.id == anime.id }
            store.removeAll(toRemove)
            new
        }
        if (_queueState.value.isEmpty()) stop()
    }


       
    fun removeFromQueue(episodes: List<Episode>) {
        val episodeIds = episodes.map { it.id }
        val toRemove = queueState.value.filter { it.episode.id in episodeIds }
        toRemove.forEach {
            if (it.episode.id in activeDownloads.keys) {
                activeDownloads[it.episode.id]?.cancel()
                activeDownloads.remove(it.episode.id)
            }
            it.status = Download.State.NOT_DOWNLOADED
            it.clearProgress()
            notifier.dismissProgress(it)
            deleteSandboxDir(it)
        }
        _queueState.update { current ->
            val new = current.filterNot { it.episode.id in episodeIds }
            store.removeAll(toRemove)
            new
        }
        if (_queueState.value.isEmpty()) stop()
    }


    private fun notifyProgress(download: Download) {
        _queueState.update { it }
        notifier.onProgressChange(download)
    }

    private fun isNetworkConnected(): Boolean {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val network = connectivityManager?.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private suspend fun <T> retry(
        times: Int = 5,
        initialDelay: Long = 1000,
        maxDelay: Long = 15000,
        factor: Double = 2.0,
        block: suspend () -> T,
    ): T {
        var currentDelay = initialDelay
        repeat(times - 1) { attempt ->
            try {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()

                if (!isNetworkConnected()) {
                    throw IOException("No internet connection")
                }

                return block()
            } catch (e: Exception) {
                if (e is CancellationException) throw e

                if (e is HttpException) {
                    val code = e.code
                    if (code == 401 || code == 403 || code == 404 || code == 410) {
                        logcat(LogPriority.ERROR) { "Fatal HTTP $code. Aborting retry." }
                        throw e
                    }
                }

                val jitter = Random.nextLong(0, 500)
                val backoff = (currentDelay * factor).toLong().coerceAtMost(maxDelay)
                delay(backoff + jitter)
                currentDelay = backoff
                logcat(LogPriority.WARN) { "Retry attempt ${attempt + 1} failed for network reason, backing off..." }
            }
        }
        return block()
    }

    private fun sweepOrphanedFiles(activeDownloads: List<Download>) {
        launchIO {
            try {
                val sandboxRoot = context.getExternalFilesDir("downloads") ?: return@launchIO
                if (!sandboxRoot.exists()) return@launchIO

                val expectedDirs = activeDownloads.map {
                    provider.getEpisodeDirName(it.episode.name, it.episode.scanlator)
                }.toSet()

                sandboxRoot.listFiles()?.forEach { file ->
                    if (file.isDirectory && file.name !in expectedDirs) {
                        logcat(LogPriority.INFO) { "Janitor Protocol: Deleting orphaned sandbox directory: ${file.name}" }
                        file.deleteRecursively()
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to sweep orphaned files" }
            }
        }
    }
      // ANZ -->
    private suspend fun resolveMediaFireVideo(video: Video): Video = withContext(Dispatchers.IO) {
        val rawUrl = video.videoUrl.trim()
        val url = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl

        if (!url.contains("mediafire.com", ignoreCase = true) ||
            (url.contains("download", ignoreCase = true) && !url.contains("/file/", ignoreCase = true))
        ) {
            return@withContext if (url != video.videoUrl) video.copy(videoUrl = url) else video
        }

        val cleanUserAgent = video.headers?.get("User-Agent")
            ?: "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", cleanUserAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
            .build()

        val html = networkHelper.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("MediaFire HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }

        // 1. Extraer href directo del botón #downloadButton (soporta http/https o //)
        val buttonTag = Regex("""<a[^>]*id=["']downloadButton["'][^>]*>""", RegexOption.IGNORE_CASE)
            .find(html)?.value.orEmpty()

        val directHref = Regex("""href=["']((?:https?:)?//[^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(buttonTag)?.groupValues?.getOrNull(1)
            ?.takeIf { !it.contains("javascript:", ignoreCase = true) && it != "#" }

        // 2. Respaldo: data-scrambled-url en Base64
        val scrambledBase64 = Regex("""data-scrambled-url=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(buttonTag)?.groupValues?.getOrNull(1)
        val unscrambledUrl = scrambledBase64?.let { b64 ->
            runCatching {
                String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()
        }?.takeIf { it.startsWith("http") || it.startsWith("//") }

        // 3. Respaldo general: cualquier enlace download*.mediafire.com
        val fallbackDirect = Regex("""(?:https?:)?//download\d*\.mediafire\.com/[^"'\s<>]+""", RegexOption.IGNORE_CASE)
            .find(html)?.value

        val extracted = (directHref ?: unscrambledUrl ?: fallbackDirect)
            ?.replace("&amp;", "&")
            ?.trim()
            ?: throw IOException("No se pudo extraer el enlace directo de MediaFire")

        val finalDirectUrl = if (extracted.startsWith("//")) "https:$extracted" else extracted

        val cleanHeaders = Headers.Builder()
            .add("User-Agent", cleanUserAgent)
            .add("Referer", url)
            .build()

        logcat(LogPriority.INFO) { "MediaFire resolved direct URL: $finalDirectUrl" }
        video.copy(
            videoUrl = finalDirectUrl,
            headers = cleanHeaders,
        )
    }
    // ANZ <--

    private fun isDashStream(video: Video): Boolean {
        val url = video.videoUrl
        return url.contains(".mpd", ignoreCase = true) ||
            url.contains("/mp4-dash/", ignoreCase = true)
    }

    private fun isHlsStreamByProbe(video: Video, client: okhttp3.OkHttpClient): Boolean {
        if (isDashStream(video)) return false
        val url = video.videoUrl
        if (url.contains("m3u8", ignoreCase = true) ||
            url.contains("/hls/", ignoreCase = true) ||
            url.contains("/oppai/") ||
            url.contains("/proxy/oppai/")
        ) {
            return true
        }

        val cleanPath = url.substringBefore("?").lowercase()
        if (cleanPath.endsWith(".mp4") || cleanPath.endsWith(".mkv") || cleanPath.endsWith(".webm")) {
            return false
        }
        return try {
            val req = Request.Builder()
                .url(url)
                .headers(getHeaders(video))
                .header("Range", "bytes=0-127")
                .build()
            client.newCall(req).execute().use { resp ->
                val contentType = resp.header("Content-Type").orEmpty()
                if (contentType.contains("mpegurl", ignoreCase = true) ||
                    contentType.contains("dash+xml", ignoreCase = true)
                ) {
                    return@use true
                }
                val peek = resp.peekBody(128).string().trimStart()
                peek.startsWith("#EXTM3U") || peek.startsWith("<MPD") || peek.startsWith("<?xml") && peek.contains("<MPD")
            }
        } catch (_: Exception) {
            false
        }
    }


        private fun detectEngineType(video: Video, client: okhttp3.OkHttpClient = networkHelper.downloadClient): String {
        return when {
            video.videoUrl.startsWith("magnet") || video.videoUrl.endsWith(".torrent") -> "Torrent"
            // ANZ -->
            video.audioTracks.isNotEmpty() -> {
                if (isHlsStreamByProbe(video, client)) "HLS_MUX" else "DASH"
            }
            // ANZ <--
            isHlsStreamByProbe(video, client) -> "HLS"
            isDashStream(video) ||
                (video.videoUrl.contains("/playback/") && !video.videoUrl.contains(".mp4")) -> "DASH"
            else -> "Normal"
        }
    }



    private suspend fun downloadEpisode(download: Download) {
        val previousState = download.interruptedState ?: download.status
        download.interruptedState = null

        val animeDir = provider.getAnimeDir(download.anime.ogTitle, download.source)
        val episodeDirname = provider.getEpisodeDirName(download.episode.name, download.episode.scanlator)

        // Sandbox Storage: Protected from OS Cache cleanup
        val sandboxDir = File(context.getExternalFilesDir("downloads"), episodeDirname)
        if (!sandboxDir.exists() && !sandboxDir.mkdirs()) {
            throw IOException("Failed to create sandbox directory: ${sandboxDir.absolutePath}")
        }

        val videoFilename = DiskUtil.buildValidFilename(download.episode.name)

        notifier.onProgressChange(download)
        try {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()

            val mergedFile = File(sandboxDir, "$videoFilename.tmp")

            // RECOVERY: Handle interrupted FINALIZING state
            if (previousState == Download.State.FINALIZING && mergedFile.exists()) {
                val recoveredFile = UniFile.fromFile(mergedFile)
                    ?: throw IOException("Recovered merge file is no longer accessible: ${mergedFile.absolutePath}")
                finalizeDownload(download, recoveredFile, animeDir, episodeDirname)
                return
            }

            download.status = Download.State.DOWNLOADING
            notifyProgress(download)
            val video = retry {
                download.video?.takeIf { it.videoUrl.isRemote() } ?: run {
                    val hosters = EpisodeLoader.getHosters(
                        download.episode,
                        download.anime,
                        download.source as AnimeSource,
                        allowDownloaded = false,
                    )
                    val defaultSelector = eu.kanade.tachiyomi.ui.player.utils.DefaultStreamPreferenceStore(
                        Injekt.get<eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences>(),
                    ).getEffectiveSelector(download.anime.id)
                    if (defaultSelector.isNotBlank()) {
                        HosterLoader.resolveDefaultStream(download.source as AnimeSource, hosters, defaultSelector)
                    } else {
                        null
                    } ?: HosterLoader.getBestVideo(download.source as AnimeSource, hosters)
                } ?: throw Exception(context.stringResource(MR.strings.video_list_empty_error))
            }.also { download.video = it }

            var downloadHttpServer: HttpServer? = null
            try {
                if (video.usesHttpServer() && download.source is AnimeHttpSource) {
                    val httpSource = download.source as AnimeHttpSource
                    val port = httpSource.createHttpServer()?.let { server ->
                        downloadHttpServer = server
                        server.start()
                        server.listeningPort
                    } ?: 0
                    if (port > 0) {
                        val rewritten = video.copyHttpServer(port)
                        download.video = rewritten
                    }
                }

             val resolvedMediaFire = resolveMediaFireVideo(download.video ?: video)
             val enrichedVideo = eu.kanade.tachiyomi.util.subtitles.SubtitleAutoResolver.enrich(
                 resolvedMediaFire,
                 download.source as? AnimeSource,
             )
             download.video = enrichedVideo
             val effectiveVideo = enrichedVideo

                val baseSourceClient = (download.source as? HttpSource)?.client
                val hlsDispatcher = okhttp3.Dispatcher().apply {
                    maxRequests = 96
                    maxRequestsPerHost = 48
                }
                val hlsPool = okhttp3.ConnectionPool(48, 5, java.util.concurrent.TimeUnit.MINUTES)
                val fastSourceClient = networkHelper.downloadClient.newBuilder()
                    .apply {
                        if (baseSourceClient != null) {
                            cookieJar(baseSourceClient.cookieJar)
                        }
                    }
                    .dispatcher(hlsDispatcher)
                    .connectionPool(hlsPool)
                    .build()



                download.engineType = detectEngineType(effectiveVideo, fastSourceClient)

                kotlinx.coroutines.currentCoroutineContext().ensureActive()

                try {
                    downloadSubtitles(effectiveVideo, sandboxDir, videoFilename, download.source as? AnimeSource)
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Subtitles failed but continuing download: ${e.message}" }
                }


                val useExternalForSource = download.changeDownloader ||
                    preferences.effectiveUseExternalDownloader(download.source.id)
                if (useExternalForSource) {
                    val success = externalDownload(download, animeDir, episodeDirname)
                    if (success) return else throw Exception("Could not open external downloader")
                }

                val videoFile = try {
                    when (download.engineType) {
                        "Torrent" -> torrentDownload(download, sandboxDir, videoFilename)
                        "HLS_MUX" -> anikkuFallbackDownload(download, effectiveVideo, sandboxDir, videoFilename)
                        "HLS" -> nativeHlsDownload(download, sandboxDir, videoFilename, customClient = fastSourceClient)
                        "DASH" -> anikkuFallbackDownload(download, effectiveVideo, sandboxDir, videoFilename)
                        else -> internalDownload(download, sandboxDir, videoFilename)
                    }

                } catch (primaryError: Exception) {
                    if (primaryError is CancellationException || download.engineType == "Torrent") {
                        throw primaryError
                    }
                    // Si ya había descargado casi todo el HLS y falló al final, no duplicar descarga completa
                    if (download.totalSegments > 0 && download.downloadedSegments > (download.totalSegments * 0.8)) {
                        throw primaryError
                    }
                    logcat(LogPriority.WARN, primaryError) { "Primary engine (${download.engineType}) failed, trying Anikku direct fallback..." }
                    anikkuFallbackDownload(download, effectiveVideo, sandboxDir, videoFilename)
                }

                // Filtro anti-señuelo (ej. VOE entrega clips falsos de 1-5 MB)
                val minValidVideoBytes = 8L * 1024 * 1024
                if (videoFile.length() < minValidVideoBytes) {
                    val badSizeMb = videoFile.length() / (1024 * 1024)
                    videoFile.delete()
                    download.video = null
                    throw IOException("Video señuelo o incompleto descartado (${badSizeMb} MB)")
                }


                // ANZ -->
                val remuxed = try {
                    remuxSidecars(download, videoFile, sandboxDir, videoFilename)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Sidecar remux skipped: ${e.message}" }
                    null
                }

                // Guardado plano directo en animeDir con nombre estilo Emby: "Anime S01E01.mp4/mkv"
                finalizeDownload(
                    download = download,
                    videoFile = remuxed?.file ?: videoFile,
                    publicDir = animeDir,
                    filename = episodeDirname,
                    overrideExt = remuxed?.extension,
                )
                // ANZ <--
            } finally {
                downloadHttpServer?.stop()
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Download failed" }
            if (e !is CancellationException) {
                if (e.message?.contains("403") == true || e.message?.contains("410") == true) {
                    download.video = null
                }
                download.status = Download.State.ERROR
                notifyProgress(download)
                notifier.onError(e.message)
            }
        }
    }

    private fun checkFreeSpace(dir: File, requiredSize: Long) {
        val stats = StatFs(dir.absolutePath)
        val available = stats.availableBlocksLong * stats.blockSizeLong
        if (available < requiredSize + MIN_DISK_SPACE) {
            throw IOException(context.stringResource(MR.strings.download_insufficient_space))
        }
    }

    private suspend fun downloadSubtitles(
        video: Video,
        sandboxDir: File,
        videoFilename: String,
        source: AnimeSource? = null,
    ) {
        if (video.subtitleTracks.isEmpty()) return

        val client = (source as? HttpSource)?.client ?: networkHelper.client
        val headers = getHeaders(video)
        val fallbackHeaders = headers.newBuilder()
            .removeAll("Referer")
            .removeAll("Origin")
            .build()

        coroutineScope {
            video.subtitleTracks.forEach { originalTrack ->
                launch {
                    val resolvedTracks = StremioSubtitleResolver.resolve(originalTrack, headers)
                    resolvedTracks.forEach { track ->
                        val cleanUrl = track.url.substringBefore("?")
                        val subExt = when {
                            cleanUrl.endsWith(".vtt", ignoreCase = true) -> "vtt"
                            cleanUrl.endsWith(".ass", ignoreCase = true) -> "ass"
                            else -> "srt"
                        }
                        val filename = "$videoFilename.${track.lang}.$subExt"
                        val subFile = File(sandboxDir, filename)
                        if (subFile.exists() && subFile.length() > 0) return@forEach

                        if (track.url.isBlank()) return@forEach

                        if (track.url.startsWith("file://")) {
                            try {
                                val sourceFile = File(track.url.removePrefix("file://"))
                                if (sourceFile.exists()) {
                                    sourceFile.inputStream().use { input ->
                                        java.io.FileOutputStream(subFile).use { output ->
                                            input.copyTo(output)
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                logcat(LogPriority.ERROR, e) { "Failed to copy local subtitle: ${track.url}" }
                            }
                            return@forEach
                        }

                        var useFallbackHeaders = false
                        retry(times = 3) {
                            val reqHeaders = if (useFallbackHeaders) fallbackHeaders else headers
                            val req = Request.Builder().url(track.url).headers(reqHeaders).build()
                            client.newCall(req).execute().use { res ->
                                if (res.code == 403 && !useFallbackHeaders) {
                                    useFallbackHeaders = true
                                    throw IOException("Retrying subtitle with fallback headers (403)")
                                }
                                if (!res.isSuccessful) throw IOException("Failed to download subtitle: ${res.code}")
                                res.body?.byteStream()?.use { input ->
                                    java.io.FileOutputStream(subFile).use { output ->
                                        input.copyTo(output)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ANZ -->
       private suspend fun remuxSidecars(
        download: Download,
        videoFile: UniFile,
        sandboxDir: File,
        videoFilename: String,
    ): RemuxResult? {
        val source = getLocalFile(videoFile)?.takeIf { it.length() > 0L } ?: return null
        val subtitles = if (preferences.remuxSidecarSubtitles().get()) {
            collectSidecarSubtitles(sandboxDir, videoFilename)
        } else {
            emptyList()
        }
        return when {
            subtitles.isNotEmpty() && hasSpaceForRemux(source, sandboxDir) -> {
                performRemux(download, source, sandboxDir, videoFilename, subtitles)
            }
            isMpegTsFile(source) && hasSpaceForRemux(source, sandboxDir) -> {
                remuxMpegTsToMp4(download, source, sandboxDir, videoFilename)
            }
            else -> null
        }
    }

    private fun isMpegTsFile(file: File): Boolean {
        if (!file.exists() || file.length() < 377L) return false
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(377)
                val read = input.read(header)
                read >= 377 &&
                    header[0] == 0x47.toByte() &&
                    header[188] == 0x47.toByte() &&
                    header[376] == 0x47.toByte()
            }
        }.getOrDefault(false)
    }

    private suspend fun remuxMpegTsToMp4(
        download: Download,
        source: File,
        sandboxDir: File,
        videoFilename: String,
    ): RemuxResult? {
        val output = File(sandboxDir, "$videoFilename.mp4.remux.tmp")
        download.status = Download.State.MERGING
        download.progress = 0
        download.activeThreads = 0
        notifyProgress(download)

        val arguments = arrayOf(
            "-y",
            "-i",
            source.absolutePath,
            "-c",
            "copy",
            "-bsf:a",
            "aac_adtstoasc",
            "-movflags",
            "+faststart",
            "-f",
            "mp4",
            output.absolutePath,
        )

        val duration = download.totalDuration
        var lastNotified = System.currentTimeMillis()

        val success = suspendCancellableCoroutine { continuation ->
            val session = FFmpegKit.executeWithArgumentsAsync(
                arguments,
                { continuation.resume(ReturnCode.isSuccess(it.getReturnCode())) },
                { log ->
                    if (log.level <= Level.AV_LOG_WARNING) {
                        logcat(LogPriority.WARN) { "FFmpeg TS->MP4: ${log.message}" }
                    }
                },
                { stats ->
                    if (duration > 0L) {
                        val seconds = stats.time / MILLIS_PER_SECOND
                        download.progress = (FULL_PROGRESS * seconds / duration).toInt().coerceIn(0, FULL_PROGRESS - 1)
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastNotified > REMUX_NOTIFY_INTERVAL_MS) {
                        lastNotified = now
                        notifier.onProgressChange(download)
                    }
                },
            )
            continuation.invokeOnCancellation {
                session.cancel()
                output.delete()
            }
        }

        if (!success || !output.exists() || output.length() == 0L) {
            output.delete()
            return null
        }

        val finalMp4 = File(sandboxDir, "$videoFilename.mp4")
        if (finalMp4.absolutePath != source.absolutePath) finalMp4.delete()
        if (!output.renameTo(finalMp4)) {
            output.copyTo(finalMp4, overwrite = true)
            output.delete()
        }
        if (source.absolutePath != finalMp4.absolutePath) {
            source.delete()
        }

        download.progress = FULL_PROGRESS
        notifyProgress(download)
        return UniFile.fromFile(finalMp4)?.let { RemuxResult(it, "mp4") }
    }


    private suspend fun performRemux(
        download: Download,
        source: File,
        sandboxDir: File,
        videoFilename: String,
        subtitles: List<SidecarSubtitle>,
    ): RemuxResult? {
        val output = File(sandboxDir, "$videoFilename.remux.tmp")
        download.status = Download.State.MERGING
        download.progress = 0
        download.activeThreads = 0
        notifyProgress(download)

        val codecs = if (subtitles.any { it.needsConversion }) listOf("ass", "srt") else listOf("copy")
        var result: RemuxResult? = null
        for (codec in codecs) {
            output.delete()
            if (runFFmpegRemux(download, source, output, subtitles, codec)) {
                result = publishRemuxedFile(download, source, output, sandboxDir, videoFilename, subtitles)
                break
            }
            logcat(LogPriority.WARN) { "Sidecar remux with '$codec' failed" }
        }

        if (result == null) {
            output.delete()
            logcat(LogPriority.WARN) { "Keeping plain video file and subtitle sidecars" }
        }
        return result
    }

     private fun publishRemuxedFile(
        download: Download,
        source: File,
        output: File,
        sandboxDir: File,
        videoFilename: String,
        subtitles: List<SidecarSubtitle>,
    ): RemuxResult? {
        val muxed = File(sandboxDir, "$videoFilename.mkv")
        if (muxed.absolutePath != source.absolutePath) muxed.delete()
        if (!output.renameTo(muxed)) {
            output.copyTo(muxed, overwrite = true)
            output.delete()
        }
        if (source.absolutePath != muxed.absolutePath) {
            source.delete()
        }
        sandboxDir.listFiles()?.forEach { file ->
            val ext = file.extension.lowercase()
            if (file.name.startsWith("$videoFilename.") && ext in SIDECAR_SUBTITLE_EXTENSIONS) {
                file.delete()
            }
        }
        download.progress = FULL_PROGRESS
        notifyProgress(download)
        return UniFile.fromFile(muxed)?.let { RemuxResult(it, "mkv") }
    }

    private suspend fun runFFmpegRemux(
        download: Download,
        source: File,
        output: File,
        subtitles: List<SidecarSubtitle>,
        convertedCodec: String,
    ): Boolean {
        val arguments = buildRemuxArguments(source, output, subtitles, convertedCodec)
        val duration = download.totalDuration
        var lastNotified = System.currentTimeMillis()

        val logCallback = LogCallback { log ->
            if (log.level <= Level.AV_LOG_WARNING) {
                logcat(LogPriority.WARN) { "FFmpeg remux: ${log.message}" }
            }
        }
        val statCallback = StatisticsCallback { stats ->
            if (duration > 0L) {
                val seconds = stats.time / MILLIS_PER_SECOND
                download.progress = (FULL_PROGRESS * seconds / duration).toInt().coerceIn(0, FULL_PROGRESS - 1)
            }
            val now = System.currentTimeMillis()
            if (now - lastNotified > REMUX_NOTIFY_INTERVAL_MS) {
                lastNotified = now
                notifier.onProgressChange(download)
            }
        }

        return suspendCancellableCoroutine { continuation ->
            val session = FFmpegKit.executeWithArgumentsAsync(
                arguments,
                { continuation.resume(ReturnCode.isSuccess(it.getReturnCode())) },
                logCallback,
                statCallback,
            )
            continuation.invokeOnCancellation {
                session.cancel()
                output.delete()
            }
        }
    }
    // ANZ <--
    private suspend fun finalizeDownload(
        download: Download,
        videoFile: UniFile,
        publicDir: UniFile,
        filename: String,
        overrideExt: String? = null,
    ) {
        download.status = Download.State.FINALIZING
        download.progress = 0
        notifyProgress(download)

        val useSubfolder = preferences.effectiveUseSubfolderStructure(download.source.id)
        val targetDir = if (useSubfolder) {
            publicDir.createDirectory(filename)
                ?: throw IOException("Could not create episode directory: $filename")
        } else {
            publicDir
        }

        // Nombre estilo Emby: "Nombre del Anime S01E01"
        val baseTitle = provider.getEmbyEpisodeBaseName(download.anime, download.episode)
        val finalExt = overrideExt ?: if (
            download.video?.videoUrl?.contains(".mp4") == true &&
            download.engineType != "DASH"
        ) {
            "mp4"
        } else {
            "mkv"
        }
        val finalName = "$baseTitle.$finalExt"

        val existingFile = targetDir.findFile(finalName)
        val isAlreadyAtDestination = (existingFile != null && existingFile.uri == videoFile.uri) ||
            (
                existingFile != null &&
                    existingFile.length() > 0 &&
                    videoFile.length() > 0 &&
                    existingFile.length() == videoFile.length()
                )

        if (!isAlreadyAtDestination) {
            existingFile?.delete()

            val localSource = getLocalFile(videoFile)
            val localDestDir = if (targetDir.uri.scheme == "file") getLocalFile(targetDir) else null

            if (localSource != null && localDestDir != null) {
                val localDestFile = File(localDestDir, finalName)
                if (!localSource.renameTo(localDestFile)) {
                    copyUniFile(
                        videoFile,
                        targetDir.createFile(finalName)
                            ?: throw IOException("Could not create destination file: $finalName"),
                        download,
                    )
                }
            } else {
                copyUniFile(
                    videoFile,
                    targetDir.createFile(finalName)
                        ?: throw IOException("Could not create destination file: $finalName"),
                    download,
                )
            }
        }

          // Copiar subtítulos externos solo si el archivo final NO es un .mkv con subtítulos incrustados
        val isMuxedMkv = overrideExt.equals("mkv", ignoreCase = true) ||
            (
                finalExt.equals("mkv", ignoreCase = true) &&
                    preferences.remuxSidecarSubtitles().get() &&
                    videoFile.name?.endsWith(".mkv", ignoreCase = true) == true
                )

        val videoFilename = DiskUtil.buildValidFilename(download.episode.name)
        val sandboxDir = getLocalFile(videoFile)?.parentFile ?: File(context.getExternalFilesDir("downloads"), filename)

        if (!isMuxedMkv) {
            sandboxDir.listFiles()?.forEach { file ->
                val ext = file.extension.lowercase()
                if (file.nameWithoutExtension.startsWith(videoFilename) &&
                    file.name != videoFile.name &&
                    ext in SIDECAR_SUBTITLE_EXTENSIONS &&
                    !file.name.endsWith(".part") &&
                    !file.name.endsWith(".tmp")
                ) {
                    val subSuffix = file.name.removePrefix(videoFilename)
                    val targetSubName = "$baseTitle$subSuffix"
                    targetDir.findFile(targetSubName)?.delete()
                    val subFile = targetDir.createFile(targetSubName)
                    if (subFile != null) {
                        file.inputStream().use { input ->
                            subFile.openOutputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                    }
                }
            }
        } else {
            // Limpiar posibles subtítulos externos sueltos de descargas anteriores
            targetDir.listFiles().orEmpty().forEach { existing ->
                val ext = existing.name?.substringAfterLast('.', "")?.lowercase().orEmpty()
                if (existing.name?.startsWith("$baseTitle.") == true && ext in SIDECAR_SUBTITLE_EXTENSIONS) {
                    existing.delete()
                }
            }
        }

        val animeDir = provider.getAnimeDir(download.anime.ogTitle, download.source)

        if (sandboxDir.exists()) {
            sandboxDir.deleteRecursively()
        }

        download.status = Download.State.DOWNLOADED
        notifyProgress(download)

        _queueState.update { it - download }
        store.remove(download)
        notifier.dismissProgress(download)

        val cacheEntryName = if (useSubfolder) filename else finalName
        cache.addEpisode(cacheEntryName, animeDir, download.anime)
    }

    private suspend fun copyUniFile(source: UniFile, dest: UniFile, download: Download) {
        source.openInputStream().use { input ->
            dest.openOutputStream().use { output ->
                val buffer = ByteArray(8 * 1024 * 1024)
                var bytesCopied = 0L
                val totalBytes = source.length()
                var read: Int
                var lastUpdate = System.currentTimeMillis()

                while (input.read(buffer).also { read = it } != -1) {
                    coroutineContext.ensureActive()
                    output.write(buffer, 0, read)
                    bytesCopied += read

                    val now = System.currentTimeMillis()
                    if (now - lastUpdate > 1000 || bytesCopied == totalBytes) {
                        download.progress = ((bytesCopied.toDouble() / totalBytes.coerceAtLeast(1L)) * 100).toInt()
                        notifier.onProgressChange(download)
                        store.update(download)
                        lastUpdate = now
                    }
                }
            }
        }
    }

    private fun getHeaders(video: Video): Headers {
        val builder = (video.headers ?: Headers.headersOf()).newBuilder()
        if (builder.get("User-Agent") == null) {
            builder.add("User-Agent", networkHelper.defaultUserAgentProvider())
        }
        if (video.videoUrl.contains("animeonsen", ignoreCase = true)) {
            if (builder.get("Referer") == null) builder.add("Referer", "https://animeonsen.xyz")
            if (builder.get("Origin") == null) builder.add("Origin", "https://animeonsen.xyz")
        }
        builder.removeAll("Sec-Fetch-Dest")
        builder.removeAll("Sec-Fetch-Mode")
        builder.removeAll("Sec-Fetch-Site")
        builder.removeAll("Sec-Fetch-User")
        builder.removeAll("X-Requested-With")
        return builder.build()

    }
    private suspend fun internalDownload(download: Download, sandboxDir: File, filename: String): UniFile {
        val video = download.video!!

        if (!video.videoUrl.startsWith("http", ignoreCase = true)) {
            throw IllegalArgumentException(
                "Cannot download from non-HTTP URL (scheme: ${video.videoUrl.substringBefore(":")})",
            )
        }

        val isTorrentStream = TorrentServerUtils.isTorrentServerUrl(video.videoUrl)
        val client = if (isTorrentStream) networkHelper.torrentClient else rememberCleanDownloadClient(networkHelper.downloadClient)
        val host = Uri.parse(video.videoUrl).host ?: ""
        val threadCount = if (isTorrentStream) 1 else calculateDynamicConcurrency(host, download.source.id)
        val headers = getHeaders(video)

        var size = download.totalSize
        if (size <= 0 && !isTorrentStream) {
            try {
                client.newCall(Request.Builder().url(video.videoUrl).headers(headers).head().build()).execute().use { res ->
                    size = if (res.isSuccessful) res.header("Content-Length")?.toLongOrNull() ?: -1L else -1L
                }
            } catch (e: Exception) {
                logcat(LogPriority.DEBUG) { "HEAD request failed: ${e.message}" }
            }

            if (size <= 0) {
                try {
                    client.newCall(Request.Builder().url(video.videoUrl).headers(headers).header("Range", "bytes=0-0").build()).execute().use { res ->
                        val contentRange = res.header("Content-Range")
                        size = if (contentRange != null) {
                            contentRange.substringAfterLast("/").toLongOrNull() ?: -1L
                        } else {
                            res.header("Content-Length")?.toLong() ?: -1L
                        }
                    }
                } catch (e: Exception) {
                    logcat(LogPriority.DEBUG) { "Fallback GET failed: ${e.message}" }
                }
            }

            download.totalSize = size
        }

        if (size > 0) checkFreeSpace(sandboxDir, size)

        download.activeThreads = threadCount

        val finalFile = File(sandboxDir, "$filename.tmp")
        val downloadedBytes = LongAdder()

        if (size > 0 && threadCount > 1) {
            download.partProgress.clear()
            val partSize = size / threadCount
            coroutineScope {
                (0 until threadCount).map { i ->
                    async {
                        val partFile = File(sandboxDir, "$filename.part$i")
                        var localDownloaded = partFile.length()
                        downloadedBytes.add(localDownloaded)

                        val partTotalSize = if (i == threadCount - 1) size - (i * partSize) else partSize
                        download.partProgress[i] = (localDownloaded.toDouble() / partTotalSize.coerceAtLeast(1L)).toFloat().coerceIn(0f, 1f)

                        retry(times = 5) {
                            val start = i * partSize + localDownloaded
                            val end = if (i == threadCount - 1) size - 1 else (i + 1) * partSize - 1

                            if (start > end) {
                                download.partProgress[i] = 1f
                                return@retry
                            }

                            val req = Request.Builder().url(video.videoUrl).headers(headers)
                                .header("Range", "bytes=$start-$end").build()
                            client.newCall(req).execute().use { res ->
                                if (!res.isSuccessful) throw IOException("Unexpected code $res")
                                val source = res.body?.source() ?: throw IOException("Empty body")
                                java.io.FileOutputStream(partFile, true).use { out ->
                                    val buffer = BufferPool.obtain()
                                    try {
                                        var read: Int
                                        var lastUpdate = System.currentTimeMillis()
                                        while (source.read(buffer).also { read = it } != -1) {
                                            coroutineContext.ensureActive()
                                            if (download.status == Download.State.PAUSED) throw CancellationException()
                                            out.write(buffer, 0, read)
                                            localDownloaded += read
                                            downloadedBytes.add(read.toLong())

                                            download.partProgress[i] = (localDownloaded.toDouble() / partTotalSize.coerceAtLeast(1L)).toFloat().coerceIn(0f, 1f)

                                            val now = System.currentTimeMillis()
                                            if (now - lastUpdate > 500) {
                                                download.update(downloadedBytes.sum(), size, false)
                                                notifier.onProgressChange(download)
                                                store.update(download)
                                                lastUpdate = now
                                            }
                                        }
                                    } finally {
                                        BufferPool.recycle(buffer)
                                    }
                                }
                            }
                        }
                    }
                }.awaitAll()
            }

            download.status = Download.State.MERGING
            download.progress = 0
            notifyProgress(download)

            java.io.FileOutputStream(finalFile).use { outStream ->
                val outChannel = outStream.channel
                val partFiles = (0 until threadCount).map { File(sandboxDir, "$filename.part$it") }
                mergeChannels(partFiles, outChannel, download)
            }
            return UniFile.fromFile(finalFile)!!
        } else {
            download.partProgress.clear()
            retry {
                val start = if (finalFile.exists()) finalFile.length() else 0L
                if (size > 0) download.partProgress[0] = (start.toFloat() / size).coerceIn(0f, 1f)

                val reqBuilder = Request.Builder().url(video.videoUrl).headers(headers)
                if (start > 0) reqBuilder.header("Range", "bytes=$start-")

                client.newCall(reqBuilder.build()).execute().use { res ->
                    if (!res.isSuccessful) throw IOException("Unexpected code $res")

                    val isResuming = start > 0 && res.code == 206
                    val append = isResuming
                    val actualStart = if (isResuming) start else 0L

                    val source = res.body?.source() ?: throw IOException("Empty body")
                    java.io.FileOutputStream(finalFile, append).use { out ->
                        val buffer = BufferPool.obtain()
                        try {
                            var read: Int
                            var totalRead = actualStart
                            var lastUpdate = System.currentTimeMillis()
                            while (source.read(buffer).also { read = it } != -1) {
                                coroutineContext.ensureActive()
                                if (download.status == Download.State.PAUSED) throw CancellationException()

                                out.write(buffer, 0, read)
                                totalRead += read

                                if (size > 0) download.partProgress[0] = (totalRead.toFloat() / size).coerceIn(0f, 1f)

                                val now = System.currentTimeMillis()
                                if (now - lastUpdate > 500) {
                                    download.update(totalRead, size, false)
                                    notifier.onProgressChange(download)
                                    lastUpdate = now
                                }
                            }
                        } finally {
                            BufferPool.recycle(buffer)
                        }
                    }
                }
            }
            return UniFile.fromFile(finalFile)!!
        }
    }

       private suspend fun anikkuFallbackDownload(
        download: Download,
        video: Video,
        sandboxDir: File,
        filename: String,
    ): UniFile {
        val outFile = File(sandboxDir, "$filename.mkv")
        outFile.delete()

        val baseClient = (download.source as? HttpSource)?.client
        val customDispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 96
            maxRequestsPerHost = 48
        }
        val customPool = okhttp3.ConnectionPool(48, 5, java.util.concurrent.TimeUnit.MINUTES)
        val httpClient = networkHelper.downloadClient.newBuilder()
            .apply {
                if (baseClient != null) {
                    cookieJar(baseClient.cookieJar)
                }
            }
            .dispatcher(customDispatcher)
            .connectionPool(customPool)
            .build()



        val headers = getHeaders(video)

suspend fun downloadToFile(url: String, destFile: File) = withContext(downloadDispatcher) {
            retry(times = 3) {
                val req = okhttp3.Request.Builder()
                    .url(url)
                    .headers(headers)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} al descargar $url")
                    resp.body.byteStream().use { input ->
                        destFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
        }

suspend fun fetchText(url: String): String = withContext(downloadDispatcher) {
            retry(times = 3) {
                val req = okhttp3.Request.Builder()
                    .url(url)
                    .headers(headers)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} al descargar $url")
                    resp.body.string()
                }
            }
        }

        fun resolveUrl(baseUrl: String, relativeOrFull: String): String {
            if (relativeOrFull.startsWith("http://") || relativeOrFull.startsWith("https://")) {
                return relativeOrFull
            }
            return java.net.URI(baseUrl).resolve(relativeOrFull).toString()
        }

        val discoveredMasterAudios = mutableListOf<Pair<String, String>>()
        val totalDownloadedBytes = java.util.concurrent.atomic.LongAdder()
        val audioSegsTotal = java.util.concurrent.atomic.AtomicInteger(0)
        val audioSegsDone = java.util.concurrent.atomic.AtomicInteger(0)
        val totalCombinedSegments = java.util.concurrent.atomic.AtomicInteger(0)

        val lastProgressNotify = java.util.concurrent.atomic.AtomicLong(0L)

        fun notifyThrottledProgress(newProgress: Int) {
            val minBound = download.progress.coerceIn(0, 96)
            val clamped = newProgress.coerceIn(minBound, 96)
            download.update(totalDownloadedBytes.sum(), -1L, false)
            download.progress = clamped
            val now = System.currentTimeMillis()
            val prev = lastProgressNotify.get()
            if (now - prev > 500L && lastProgressNotify.compareAndSet(prev, now)) {
                notifier.onProgressChange(download)
            }
        }
        suspend fun downloadDashToLocal(
            mpdUrl: String,
            prefix: String,
            isVideo: Boolean,
        ): String {
            val dashDir = File(sandboxDir, "${filename}_${prefix}_dash").apply {
                deleteRecursively()
                mkdirs()
            }

            val mpdXml = fetchText(mpdUrl)
            val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
            }
            val doc = factory.newDocumentBuilder().parse(org.xml.sax.InputSource(java.io.StringReader(mpdXml)))
            doc.documentElement.normalize()

            val mpdBaseUrl = run {
                val baseNodes = doc.getElementsByTagName("BaseURL")
                if (baseNodes.length > 0 && baseNodes.item(0).textContent.isNotBlank()) {
                    resolveUrl(mpdUrl, baseNodes.item(0).textContent.trim())
                } else {
                    mpdUrl
                }
            }

            val durationAttr = doc.documentElement.getAttribute("mediaPresentationDuration")
            val totalSeconds = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?""")
                .find(durationAttr)?.let { m ->
                    val (h, min, sec) = m.destructured
                    (h.toLongOrNull() ?: 0L) * 3600 +
                        (min.toLongOrNull() ?: 0L) * 60 +
                        (sec.toDoubleOrNull()?.toLong() ?: 0L)
                } ?: download.totalDuration.takeIf { it > 0L } ?: 1440L

            val adaptationSets = doc.getElementsByTagName("AdaptationSet")
            val localTrackFiles = mutableListOf<File>()
            val dSign = '$'
            if (isVideo) {
                download.segmentProgress.clear()
                download.downloadedSegments = 0
                totalCombinedSegments.set(0)
            }

            for (aIdx in 0 until adaptationSets.length) {
                val aElem = adaptationSets.item(aIdx) as? org.w3c.dom.Element ?: continue
                val contentType = aElem.getAttribute("contentType").lowercase()
                val mimeType = aElem.getAttribute("mimeType").lowercase()
                val isVideoSet = contentType == "video" || mimeType.startsWith("video/")
                val isAudioSet = contentType == "audio" || mimeType.startsWith("audio/")
                if (!isVideoSet && !isAudioSet) continue

                val reps = aElem.getElementsByTagName("Representation")
                var bestRep: org.w3c.dom.Element? = null
                var bestBw = -1L
                for (rIdx in 0 until reps.length) {
                    val rElem = reps.item(rIdx) as? org.w3c.dom.Element ?: continue
                    val bw = rElem.getAttribute("bandwidth").toLongOrNull() ?: 0L
                    if (bestRep == null || bw > bestBw) {
                        bestBw = bw
                        bestRep = rElem
                    }
                }
                if (bestRep == null) continue

                val repId = bestRep.getAttribute("id")
                val repBaseUrl = bestRep.getElementsByTagName("BaseURL").let { nodes ->
                    if (nodes.length > 0 && nodes.item(0).textContent.isNotBlank()) {
                        resolveUrl(mpdBaseUrl, nodes.item(0).textContent.trim())
                    } else {
                        mpdBaseUrl
                    }
                }

                val segTemplate = (bestRep.getElementsByTagName("SegmentTemplate").item(0)
                    ?: aElem.getElementsByTagName("SegmentTemplate").item(0)) as? org.w3c.dom.Element

                fun expandTemplate(tmpl: String, number: Long = 0L, time: Long = 0L): String {
                    return tmpl
                        .replace("${dSign}RepresentationID${dSign}", repId)
                        .replace("${dSign}Bandwidth${dSign}", bestBw.coerceAtLeast(0L).toString())
                        .replace("${dSign}Number${dSign}", number.toString())
                        .replace("${dSign}Time${dSign}", time.toString())
                        .let { s ->
                            Regex("""\${dSign}Number%0(\d+)d\${dSign}""").replace(s) { m ->
                                val width = m.groupValues[1].toIntOrNull() ?: 1
                                "%0${width}d".format(number)
                            }
                        }
                }

                val trackOutFile = File(dashDir, "track_${aIdx}_${if (isVideoSet) "v" else "a"}.mp4")
                if (segTemplate != null) {
                    val initAttr = segTemplate.getAttribute("initialization")
                    val mediaAttr = segTemplate.getAttribute("media")
                    val startNumber = segTemplate.getAttribute("startNumber").toLongOrNull() ?: 1L
                    val timescale = segTemplate.getAttribute("timescale").toLongOrNull()?.coerceAtLeast(1L) ?: 1L
                    val duration = segTemplate.getAttribute("duration").toLongOrNull() ?: 0L
                    val segmentUrls = mutableListOf<String>()

                    val timelineNode = segTemplate.getElementsByTagName("SegmentTimeline").item(0) as? org.w3c.dom.Element
                    if (timelineNode != null) {
                        val sNodes = timelineNode.getElementsByTagName("S")
                        var currentTime = 0L
                        var currentNumber = startNumber
                        for (sIdx in 0 until sNodes.length) {
                            val sElem = sNodes.item(sIdx) as? org.w3c.dom.Element ?: continue
                            if (sElem.hasAttribute("t")) {
                                currentTime = sElem.getAttribute("t").toLongOrNull() ?: currentTime
                            }
                            val d = sElem.getAttribute("d").toLongOrNull() ?: continue
                            val r = sElem.getAttribute("r").toLongOrNull() ?: 0L
                            val count = if (r >= 0) r + 1 else 1L
                            for (k in 0 until count) {
                                segmentUrls.add(resolveUrl(repBaseUrl, expandTemplate(mediaAttr, currentNumber, currentTime)))
                                currentTime += d
                                currentNumber++
                            }
                        }
                    } else if (duration > 0L) {
                        val segSeconds = duration.toDouble() / timescale.toDouble()
                        val estimatedCount = kotlin.math.ceil(totalSeconds / segSeconds).toInt().coerceIn(1, 5000)
                        for (i in 0 until estimatedCount) {
                            val num = startNumber + i
                            segmentUrls.add(resolveUrl(repBaseUrl, expandTemplate(mediaAttr, num, i * duration)))
                        }
                    }

                    val initFile = File(dashDir, "init_$aIdx.m4s")
                    if (initAttr.isNotBlank()) {
                        downloadToFile(resolveUrl(repBaseUrl, expandTemplate(initAttr)), initFile)
                        totalDownloadedBytes.add(initFile.length())
                    }

                    val totalSegs = segmentUrls.size.coerceAtLeast(1)
                    val segFiles = Array<File?>(segmentUrls.size) { null }
                    val doneCount = java.util.concurrent.atomic.AtomicInteger(0)

                    val segOffset = totalCombinedSegments.getAndAdd(segmentUrls.size)
                    download.totalSegments = totalCombinedSegments.get()
                    _queueState.update { it }

                    val safeThreads = preferences.effectiveDownloadThreads(download.source.id).coerceIn(1, 32)
                    download.activeThreads = safeThreads
                    val dispatcher = downloadDispatcher.limitedParallelism(safeThreads)

                    coroutineScope {
                        segmentUrls.mapIndexed { idx, sUrl ->
                            async(dispatcher) {
                                val f = File(dashDir, "seg_${aIdx}_%05d.m4s".format(idx))
                                try {
                                    downloadToFile(sUrl, f)
                                    segFiles[idx] = f
                                    totalDownloadedBytes.add(f.length())
                                } catch (e: HttpException) {
                                    if (e.code != 404 || idx < totalSegs - 3) throw e
                                }
                                val done = doneCount.incrementAndGet()
                                download.segmentProgress[segOffset + idx] = true
                                download.downloadedSegments = download.segmentProgress.size

                                val now = System.currentTimeMillis()
                                val prev = lastProgressNotify.get()
                                if (now - prev > 500L && lastProgressNotify.compareAndSet(prev, now)) {
                                    val totalAll = totalCombinedSegments.get().coerceAtLeast(1)
                                    val pct = ((download.downloadedSegments * 90) / totalAll).coerceIn(0, 90)
                                    download.update(totalDownloadedBytes.sum(), -1L, false)
                                    download.progress = pct
                                    _queueState.update { it }
                                    notifier.onProgressChange(download)
                                }
                            }
                        }.awaitAll()
                    }

                    java.io.FileOutputStream(trackOutFile).use { out ->
                        if (initFile.exists() && initFile.length() > 0L) {
                            initFile.inputStream().use { it.copyTo(out) }
                            initFile.delete()
                        }
                        for (sf in segFiles) {
                            if (sf != null && sf.exists() && sf.length() > 0L) {
                                sf.inputStream().use { it.copyTo(out) }
                                sf.delete()
                            }
                        }
                    }
                    if (trackOutFile.exists() && trackOutFile.length() > 0L) {
                        localTrackFiles.add(trackOutFile)
                    }
                } else {
                    downloadToFile(repBaseUrl, trackOutFile)
                    totalDownloadedBytes.add(trackOutFile.length())
                    if (trackOutFile.exists() && trackOutFile.length() > 0L) {
                        localTrackFiles.add(trackOutFile)
                    }
                }
            }

            if (localTrackFiles.isEmpty()) {
                throw IOException("No se pudieron extraer pistas válidas del manifiesto DASH")
            }

            if (localTrackFiles.size >= 2 && isVideo) {
                for (i in 1 until localTrackFiles.size) {
                    discoveredMasterAudios.add("Audio $i" to localTrackFiles[i].absolutePath)
                }
            }

            return localTrackFiles.first().absolutePath
        }


        suspend fun downloadStreamToLocal(
            streamUrl: String,
            prefix: String,
            isVideo: Boolean,
        ): String {
            val isDash = streamUrl.contains(".mpd", ignoreCase = true) ||
                streamUrl.contains("/mp4-dash/", ignoreCase = true) ||
                (isVideo && download.engineType == "DASH")
            if (isDash) {
                return downloadDashToLocal(streamUrl, prefix, isVideo)
            }

            val isHls = streamUrl.contains(".m3u8", ignoreCase = true) ||
                (isVideo && download.engineType == "HLS") ||
                isHlsStreamByProbe(video.copy(videoUrl = streamUrl), httpClient)
            if (isHls) {
                val hlsDir = File(sandboxDir, "${filename}_${prefix}_hls").apply {
                    deleteRecursively()
                    mkdirs()
                }

                var playlistUrl = streamUrl
                var playlistText = fetchText(playlistUrl)
                if (playlistText.contains("#EXT-X-STREAM-INF")) {
                    val lines = playlistText.lines()
                    if (isVideo) {
                        lines
                            .filter { it.trim().startsWith("#EXT-X-MEDIA") && it.contains("TYPE=AUDIO") && it.contains("URI=\"") }
                            .forEach { mediaLine ->
                                val uri = Regex("""URI="([^"]+)"""").find(mediaLine)?.groupValues?.get(1)
                                val name = Regex("""NAME="([^"]+)"""").find(mediaLine)?.groupValues?.get(1) ?: "Audio"
                                if (!uri.isNullOrBlank()) {
                                    discoveredMasterAudios.add(name to resolveUrl(playlistUrl, uri))
                                }
                            }
                    }
                    var bestBandwidth = -1L
                    var bestSubLine: String? = null
                    var lastBandwidth = 0L
                    for (raw in lines) {
                        val t = raw.trim()
                        if (t.startsWith("#EXT-X-STREAM-INF")) {
                            lastBandwidth = Regex("""BANDWIDTH=(\d+)""").find(t)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        } else if (t.isNotEmpty() && !t.startsWith("#")) {
                            if (bestSubLine == null || lastBandwidth > bestBandwidth) {
                                bestBandwidth = lastBandwidth
                                bestSubLine = t
                            }
                            lastBandwidth = 0L
                        }
                    }
                    if (bestSubLine != null) {
                        playlistUrl = resolveUrl(playlistUrl, bestSubLine)
                        playlistText = fetchText(playlistUrl)
                    }
                }

                val keyCache = mutableMapOf<String, String>()
                val mapCache = mutableMapOf<String, String>()
                val segmentUrls = mutableListOf<Pair<Int, String>>()
                val rewrittenLines = mutableListOf<String>()
                var segIndex = 0

                for (rawLine in playlistText.lines()) {
                    val line = rawLine.trim()
                    if (line.startsWith("#EXT-X-KEY") && line.contains("URI=\"")) {
                        val uriMatch = Regex("""URI="([^"]+)"""").find(line)
                        if (uriMatch != null) {
                            val origKeyUri = uriMatch.groupValues[1]
                            val fullKeyUrl = resolveUrl(playlistUrl, origKeyUri)
                            val localKeyPath = keyCache.getOrPut(fullKeyUrl) {
                                val keyFile = File(hlsDir, "key_${keyCache.size}.key")
                                downloadToFile(fullKeyUrl, keyFile)
                                keyFile.absolutePath
                            }
                            rewrittenLines.add(line.replace("""URI="$origKeyUri"""", """URI="$localKeyPath""""))
                        } else {
                            rewrittenLines.add(rawLine)
                        }
                    } else if (line.startsWith("#EXT-X-MAP") && line.contains("URI=\"")) {
                        val uriMatch = Regex("""URI="([^"]+)"""").find(line)
                        if (uriMatch != null) {
                            val origMapUri = uriMatch.groupValues[1]
                            val fullMapUrl = resolveUrl(playlistUrl, origMapUri)
                            val localMapPath = mapCache.getOrPut(fullMapUrl) {
                                val mapFile = File(hlsDir, "init_${mapCache.size}.mp4")
                                downloadToFile(fullMapUrl, mapFile)
                                totalDownloadedBytes.add(mapFile.length())
                                mapFile.absolutePath
                            }
                            rewrittenLines.add(line.replace("""URI="$origMapUri"""", """URI="$localMapPath""""))
                        } else {
                            rewrittenLines.add(rawLine)
                        }
                    } else if (line.isNotEmpty() && !line.startsWith("#")) {
                        val fullSegUrl = resolveUrl(playlistUrl, line)
                        val segName = "seg_%05d.ts".format(segIndex)
                        segmentUrls.add(segIndex to fullSegUrl)
                        rewrittenLines.add(File(hlsDir, segName).absolutePath)
                        segIndex++
                    } else {
                        rewrittenLines.add(rawLine)
                    }
                }


                val localM3u8 = File(hlsDir, "local_playlist.m3u8")
                localM3u8.writeText(rewrittenLines.joinToString("\n"), Charsets.UTF_8)

                val totalSegs = segmentUrls.size.coerceAtLeast(1)
                val segmentOffset = if (isVideo) {
                    download.segmentProgress.clear()
                    download.downloadedSegments = 0
                    totalCombinedSegments.set(segmentUrls.size)
                    download.totalSegments = segmentUrls.size
                    0
                } else {
                    audioSegsTotal.addAndGet(totalSegs)
                    val offset = totalCombinedSegments.getAndAdd(segmentUrls.size)
                    download.totalSegments = totalCombinedSegments.get()
                    offset
                }
                val videoSegsDone = java.util.concurrent.atomic.AtomicInteger(0)

                val baseThreads = preferences.effectiveDownloadThreads(download.source.id).coerceIn(1, 64)
                val safeThreads = if (isVideo) baseThreads else maxOf(baseThreads, 32)
                if (isVideo) {
                    download.activeThreads = safeThreads
                }
                val dispatcher = downloadDispatcher.limitedParallelism(safeThreads)

                coroutineScope {
                    segmentUrls.map { (idx, segUrl) ->
                        async(dispatcher) {
                            if (idx < safeThreads) {
                                delay(idx * 20L)
                            }
                            val segFile = File(hlsDir, "seg_%05d.ts".format(idx))
                            downloadToFile(segUrl, segFile)

                            totalDownloadedBytes.add(segFile.length())
                            download.segmentProgress[segmentOffset + idx] = true
                            download.downloadedSegments = download.segmentProgress.size

                            if (isVideo) {
                                val done = videoSegsDone.incrementAndGet()
                                notifyThrottledProgress((done * 80) / totalSegs)
                            } else {
                                val done = audioSegsDone.incrementAndGet()
                                val total = audioSegsTotal.get().coerceAtLeast(1)
                                notifyThrottledProgress(80 + ((done * 16) / total))
                            }
                        }
                    }.awaitAll()
                }



                return localM3u8.absolutePath
            } else {
                val directFile = File(sandboxDir, "${filename}_${prefix}_direct.tmp")
                var totalSize = -1L
                try {
                    val headReq = okhttp3.Request.Builder().url(streamUrl).headers(headers).head().build()
                    httpClient.newCall(headReq).execute().use { resp ->
                        if (resp.isSuccessful) {
                            totalSize = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                        }
                    }
                } catch (_: Exception) {}

                val threads = preferences.effectiveDownloadThreads(download.source.id).coerceIn(1, 32)
                if (totalSize > 1024 * 1024 && threads > 1) {
                    val partSize = totalSize / threads
                    val partFiles = (0 until threads).map { i -> File(sandboxDir, "${filename}_${prefix}_part$i.tmp") }
                    coroutineScope {
                        (0 until threads).map { i ->
                            async(Dispatchers.IO) {
                                val start = i * partSize
                                val end = if (i == threads - 1) totalSize - 1 else (i + 1) * partSize - 1
                                retry(times = 3) {
                                    val req = okhttp3.Request.Builder()
                                        .url(streamUrl)
                                        .headers(headers)
                                        .header("Range", "bytes=$start-$end")
                                        .build()
                                    httpClient.newCall(req).execute().use { resp ->
                                        if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                                        resp.body.byteStream().use { input ->
                                            partFiles[i].outputStream().use { output ->
                                                val buf = ByteArray(256 * 1024)
                                                var r: Int
                                                while (input.read(buf).also { r = it } != -1) {
                                                    output.write(buf, 0, r)
                                                    totalDownloadedBytes.add(r.toLong())
                                                    if (isVideo) {
                                                        notifyThrottledProgress(((totalDownloadedBytes.sum() * 80) / totalSize).toInt())
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                    java.io.FileOutputStream(directFile).use { out ->
                        partFiles.forEach { pf ->
                            if (pf.exists()) {
                                pf.inputStream().use { it.copyTo(out) }
                                pf.delete()
                            }
                        }
                    }
                } else {
                    downloadToFile(streamUrl, directFile)
                    totalDownloadedBytes.add(directFile.length())
                    if (isVideo) notifyThrottledProgress(80)
                }
                return directFile.absolutePath
            }
        }


        fun cleanupTempFiles() {
            sandboxDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("${filename}_")) {
                    f.deleteRecursively()
                }
            }
        }

        download.status = Download.State.DOWNLOADING
        download.progress = 0
        notifier.onProgressChange(download)

        try {
            val localVideoInput = downloadStreamToLocal(video.videoUrl, "video", isVideo = true)
            download.progress = 80
            notifier.onProgressChange(download)

            val audiosToFetch = if (video.audioTracks.any { it.url.isNotBlank() }) {
                video.audioTracks.filter { it.url.isNotBlank() }.map { it.lang to it.url }
            } else {
                discoveredMasterAudios
            }
            val localAudioInputs = coroutineScope {
                audiosToFetch.mapIndexed { idx, (lang, audioUrl) ->
                    async(downloadDispatcher) {
                        try {
                            val localFile = File(audioUrl)
                            val path = if (localFile.exists() && localFile.length() > 0L) {
                                localFile.absolutePath
                            } else {
                                downloadStreamToLocal(audioUrl, "audio_$idx", isVideo = false)
                            }
                            lang to path
                        } catch (e: Exception) {
                            logcat(LogPriority.WARN, e) { "Error descargando pista de audio $lang: ${e.message}" }
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            download.progress = 95
            notifier.onProgressChange(download)

            val validSubtitles = video.subtitleTracks.filter { it.url.isNotBlank() }
            val localSubFiles = validSubtitles.mapIndexedNotNull { idx, track ->
                try {
                    val cleanUrl = track.url.substringBefore("?")
                    val ext = when {
                        cleanUrl.endsWith(".ass", ignoreCase = true) -> "ass"
                        cleanUrl.endsWith(".srt", ignoreCase = true) -> "srt"
                        else -> "vtt"
                    }
                    val subFile = File(sandboxDir, "${filename}_sub_$idx.$ext")
                    if (track.url.startsWith("http")) {
                        downloadToFile(track.url, subFile)
                    } else if (track.url.startsWith("data:")) {
                        val base64Part = track.url.substringAfter("base64,", "")
                        if (base64Part.isNotEmpty()) {
                            subFile.writeBytes(android.util.Base64.decode(base64Part, android.util.Base64.DEFAULT))
                        } else {
                            subFile.writeText(java.net.URLDecoder.decode(track.url.substringAfter(","), "UTF-8"))
                        }
                    } else {
                        File(track.url.removePrefix("file://")).copyTo(subFile, overwrite = true)
                    }
                    if (subFile.length() > 0L) track.lang to subFile else null
                } catch (_: Exception) {
                    null
                }
            }
            download.progress = 97
            download.status = Download.State.MERGING
            download.activeThreads = 0
            notifier.onProgressChange(download)

            val dropInternalAudio = if (localAudioInputs.size >= 2) {
                runCatching {
                    val probeCmd = arrayOf(
                        "-allowed_extensions",
                        "ALL",
                        "-protocol_whitelist",
                        "file,crypto,data,pipe,subfile",
                        "-v",
                        "quiet",
                        "-print_format",
                        "json",
                        "-show_streams",
                        localVideoInput,
                    )
                    val probeSession = com.arthenica.ffmpegkit.FFprobeKit.executeWithArguments(probeCmd)
                    val jsonOutput = probeSession.getAllLogsAsString().orEmpty()
                    val streamsArray = org.json.JSONObject(jsonOutput).optJSONArray("streams")
                    if (streamsArray == null || streamsArray.length() == 0) {
                        true
                    } else {
                        val externalLabels = localAudioInputs.map { it.first.lowercase().trim() }
                        var audioStreamsCount = 0
                        var allRedundant = true
                        for (i in 0 until streamsArray.length()) {
                            val streamObj = streamsArray.optJSONObject(i) ?: continue
                            if (!streamObj.optString("codec_type").equals("audio", ignoreCase = true)) continue
                            audioStreamsCount++
                            val tagsObj = streamObj.optJSONObject("tags")
                            val langTag = tagsObj?.optString("language").orEmpty().lowercase().trim()
                            val isUnlabeled = langTag.isBlank() || langTag == "und" || langTag == "unknown"
                            val isDuplicateLang = langTag.isNotBlank() && externalLabels.any { ext ->
                                ext.contains(langTag) || langTag.contains(ext.take(2))
                            }
                            if (!isUnlabeled && !isDuplicateLang) {
                                allRedundant = false
                                break
                            }
                        }
                        audioStreamsCount > 0 && allRedundant
                    }
                }.getOrDefault(true)
            } else {
                false
            }


            val args = buildList {
                add("-hide_banner")
                add("-nostdin")
                add("-y")
                if (localVideoInput.endsWith(".m3u8", ignoreCase = true)) {
                    add("-allowed_extensions")
                    add("ALL")
                }
                add("-protocol_whitelist")
                add("file,crypto,data,pipe,subfile")
                add("-i")
                add(localVideoInput)

                localAudioInputs.forEach { (_, path) ->
                    if (path.endsWith(".m3u8", ignoreCase = true)) {
                        add("-allowed_extensions")
                        add("ALL")
                    }
                    add("-protocol_whitelist")
                    add("file,crypto,data,pipe,subfile")
                    add("-i")
                    add(path)
                }

                localSubFiles.forEach { (_, f) ->
                    add("-i")
                    add(f.absolutePath)
                }

                add("-map")
                add("0:v")
                localAudioInputs.indices.forEach { i ->
                    add("-map")
                    add("${i + 1}:a")
                }
                if (!dropInternalAudio) {
                    add("-map")
                    add("0:a?")
                }


                val subOffset = 1 + localAudioInputs.size
                localSubFiles.indices.forEach { i ->
                    add("-map")
                    add("${subOffset + i}:0")
                }
                add("-map")
                add("0:s?")
                add("-map")
                add("0:t?")

                add("-c:v")
                add("copy")
                add("-c:a")
                add("copy")
                add("-c:s")
                add("copy")

                localAudioInputs.forEachIndexed { i, (lang, _) ->
                    add("-metadata:s:a:$i")
                    add("title=$lang")
                }
                localSubFiles.forEachIndexed { i, (lang, _) ->
                    add("-metadata:s:s:$i")
                    add("title=$lang")
                }

                add("-f")
                add("matroska")
                add(outFile.absolutePath)
            }.toTypedArray()

            return suspendCancellableCoroutine { continuation ->
                val session = com.arthenica.ffmpegkit.FFmpegKit.executeWithArgumentsAsync(
                    args,
                    { completedSession ->
                        cleanupTempFiles()

                        if (com.arthenica.ffmpegkit.ReturnCode.isSuccess(completedSession.getReturnCode()) && outFile.exists() && outFile.length() > 0L) {
                            download.progress = 100
                            continuation.resume(UniFile.fromFile(outFile)!!)
                        } else {
                            outFile.delete()
                            val errorTail = completedSession.getAllLogsAsString()
                                .lines()
                                .filter { it.isNotBlank() }
                                .takeLast(8)
                                .joinToString("\n")
                            continuation.resumeWithException(
                                IOException("Anikku FFmpeg fallback failed:\n$errorTail"),
                            )
                        }
                    },
                    { log ->
                        if (log.level <= com.arthenica.ffmpegkit.Level.AV_LOG_WARNING) {
                            logcat(LogPriority.WARN) { "FFmpeg fallback: ${log.message}" }
                        }
                    },
                    { statistics ->
                        if (statistics.time > 0 && download.progress in 97..98) {
                            download.progress = 99
                            notifier.onProgressChange(download)
                        }
                    },
                )
                continuation.invokeOnCancellation {
                    session.cancel()
                    cleanupTempFiles()
                }
            }
        } catch (e: Exception) {
            cleanupTempFiles()
            throw e
        }
    }
    private val cleanDownloadClients = java.util.concurrent.ConcurrentHashMap<Int, okhttp3.OkHttpClient>()

    private fun rememberCleanDownloadClient(base: okhttp3.OkHttpClient): okhttp3.OkHttpClient {
        return cleanDownloadClients.computeIfAbsent(System.identityHashCode(base)) {
            val fastDispatcher = okhttp3.Dispatcher().apply {
                maxRequests = 128
                maxRequestsPerHost = 16
            }
            val fastPool = okhttp3.ConnectionPool(16, 5, java.util.concurrent.TimeUnit.MINUTES)
            base.newBuilder()
                .dispatcher(fastDispatcher)
                .connectionPool(fastPool)
                .apply {
                    interceptors().removeAll { interceptor ->
                        val name = interceptor.javaClass.name.lowercase()
                        name.contains("ratelimit") || name.contains("throttle")
                    }
                    networkInterceptors().removeAll { interceptor ->
                        val name = interceptor.javaClass.name.lowercase()
                        name.contains("ratelimit") || name.contains("throttle")
                    }
                }
                .build()
        }
    }


    private suspend fun nativeHlsDownload(
        download: Download,
        sandboxDir: File,
        filename: String,
        customClient: okhttp3.OkHttpClient? = null,
    ): UniFile {
        val video = download.video!!
        val baseClient = customClient ?: networkHelper.downloadClient
        val client = rememberCleanDownloadClient(baseClient)
        val headers = getHeaders(video)
        val fallbackHeaders = headers.newBuilder()
            .removeAll("Referer")
            .removeAll("Origin")
            .build()

        var playlistUrl = video.videoUrl
        var lines: List<String>

        while (true) {
            val playlistRes = client.newCall(Request.Builder().url(playlistUrl).headers(headers).build()).execute()
            if (!playlistRes.isSuccessful) throw IOException("Failed to fetch playlist: ${playlistRes.code}")
            lines = playlistRes.body?.string()?.lines() ?: emptyList()
            if (lines.none { it.trimStart().startsWith("#EXTM3U") }) {
                throw IOException("Invalid HLS playlist")
            }

                       val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF") }
            if (isMaster) {
                val baseUrl = playlistUrl.substringBeforeLast("/") + "/"
                var bestBandwidth = -1L
                var bestSubUrl: String? = null
                var currentBandwidth = 0L

                for (rawLine in lines) {
                    val trimmed = rawLine.trim()
                    if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                        currentBandwidth = Regex("""BANDWIDTH=(\d+)""").find(trimmed)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    } else if (trimmed.isNotBlank() && !trimmed.startsWith("#")) {
                        if (bestSubUrl == null || currentBandwidth > bestBandwidth) {
                            bestBandwidth = currentBandwidth
                            bestSubUrl = trimmed
                        }
                        currentBandwidth = 0L
                    }
                }

                val subUrl = bestSubUrl ?: throw IOException("No variant playlist found in master playlist")
                playlistUrl = if (subUrl.startsWith("http")) subUrl else baseUrl + subUrl
                logcat(LogPriority.INFO) { "HLS Engine: Resolved master playlist to best variant ($bestBandwidth bps): $playlistUrl" }
                continue
            }

            break
        }

        val baseUrl = playlistUrl.substringBeforeLast("/") + "/"
        val segments = mutableListOf<String>()
        var encryptionKeyUrl: String? = null
        var mediaSequence = 0

        for (line in lines) {
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSequence = line.substringAfter(":").toIntOrNull() ?: 0
            } else if (line.startsWith("#EXT-X-KEY:METHOD=AES-128")) {
                val match = Regex("URI=\"([^\"]+)\"").find(line)
                encryptionKeyUrl = match?.groupValues?.get(1)
                if (encryptionKeyUrl != null && !encryptionKeyUrl.startsWith("http")) {
                    encryptionKeyUrl = baseUrl + encryptionKeyUrl
                }
            } else if (!line.startsWith("#") && line.isNotBlank()) {
                segments.add(if (line.startsWith("http")) line else baseUrl + line)
            }
        }

        if (segments.isEmpty()) throw IOException("No segments found in HLS playlist")
        download.totalSegments = segments.size

        var secretKey: javax.crypto.spec.SecretKeySpec? = null
        if (encryptionKeyUrl != null) {
            val keyRes = client.newCall(Request.Builder().url(encryptionKeyUrl).headers(headers).build()).execute()
            val keyBytes = keyRes.body?.bytes() ?: throw IOException("Failed to fetch AES key")
            secretKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
        }

        val downloadedCount = java.util.concurrent.atomic.LongAdder()
        val downloadedBytes = java.util.concurrent.atomic.LongAdder()
        val segmentIndex = java.util.concurrent.atomic.AtomicInteger(0)
        var lastUpdate = System.currentTimeMillis()

        val host = Uri.parse(video.videoUrl).host ?: ""
        val threadCount = calculateDynamicConcurrency(host, download.source.id)
        download.activeThreads = threadCount

        coroutineScope {
            repeat(threadCount) {
                launch(downloadDispatcher) {
                    val workerCipher = if (secretKey != null) javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding") else null
                    while (isActive) {

                        if (download.status == Download.State.PAUSED) break
                        val segIdx = segmentIndex.getAndIncrement()
                        if (segIdx >= segments.size) break
                        val segUrl = segments[segIdx]
                        val segmentFile = File(sandboxDir, "seg_$segIdx.part")

                        if (segmentFile.exists() && segmentFile.length() > 0) {
                            downloadedCount.increment()
                            downloadedBytes.add(segmentFile.length())
                            download.downloadedSegments = downloadedCount.sum().toInt()
                            download.segmentProgress[segIdx] = true
                            continue
                        }

                                 if (segmentFile.exists() && segmentFile.length() > 0) {
                            downloadedCount.increment()
                            downloadedBytes.add(segmentFile.length())
                            download.downloadedSegments = downloadedCount.sum().toInt()
                            download.segmentProgress[segIdx] = true
                            continue
                        }

                        var useFallbackHeaders = false
                        var attempt = 0
                        retry(times = 3) {
                            attempt++
                            if (attempt > 1) {
                                kotlinx.coroutines.delay(500L * attempt)
                            }
                            val reqHeaders = if (useFallbackHeaders) fallbackHeaders else headers
                            client.newCall(Request.Builder().url(segUrl).headers(reqHeaders).build()).execute().use { res ->
                                if (res.code == 403 && !useFallbackHeaders) {
                                    useFallbackHeaders = true
                                    throw IOException("Retrying segment with fallback headers (403)")
                                }
                                if (res.code == 401 || res.code == 403 || res.code == 404 || res.code == 410) {
                                    throw HttpException(res.code)
                                }
                                if (res.code == 429) {
                                    kotlinx.coroutines.delay(1000L)
                                }
                                if (!res.isSuccessful) throw IOException("Segment failed: ${res.code}")
                                var data = res.body?.bytes() ?: throw IOException("Empty segment")

                                coroutineContext.ensureActive()

                                workerCipher?.let { cipher ->
                                    val seqNum = mediaSequence + segIdx
                                    val ivBytes = java.nio.ByteBuffer.allocate(16).putLong(8, seqNum.toLong()).array()
                                    cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secretKey, javax.crypto.spec.IvParameterSpec(ivBytes))
                                    data = cipher.doFinal(data)
                                }

                                val tempPart = File(sandboxDir, "seg_$segIdx.tmp")
                                java.io.FileOutputStream(tempPart).use { it.write(data) }
                                if (!tempPart.renameTo(segmentFile)) {
                                    tempPart.copyTo(segmentFile, overwrite = true)
                                    tempPart.delete()
                                }

                                downloadedCount.increment()
                                downloadedBytes.add(data.size.toLong())

                                val currentCount = downloadedCount.sum().toInt()
                                download.downloadedSegments = currentCount
                                download.segmentProgress[segIdx] = true

                                val now = System.currentTimeMillis()
                                if (now - lastUpdate > 1000 || currentCount == segments.size) {
                                    lastUpdate = now
                                    download.progress = ((currentCount * 100) / segments.size.coerceAtLeast(1)).coerceIn(0, 99)
                                    download.update(downloadedBytes.sum(), -1L, false)
                                    store.update(download)
                                    notifier.onProgressChange(download)
                                }
                            }
                        }
                    }
                }
            }
        }

    return@nativeHlsDownload kotlinx.coroutines.withContext(downloadDispatcher) {
            download.status = if (secretKey != null) Download.State.DECRYPTING else Download.State.MERGING
            download.progress = 0
            notifyProgress(download)

            val finalFile = File(sandboxDir, "$filename.ts")
            val totalMergeSize = segments.indices.sumOf { File(sandboxDir, "seg_$it.part").length() }
            checkFreeSpace(sandboxDir, totalMergeSize)

                       java.io.FileOutputStream(finalFile).use { outStream ->
                val outChannel = outStream.channel
                val partFiles = segments.indices.map { File(sandboxDir, "seg_$it.part") }
                mergeChannels(partFiles, outChannel, download, totalMergeSize)
            }
            UniFile.fromFile(finalFile)!!
        }
    } 

    private fun isPackageInstalled(packageName: String): Boolean {

        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
            false
        }
    }

    private suspend fun externalDownload(download: Download, animeDir: UniFile, episodeDirname: String): Boolean {
        val video = download.video ?: return false
        val url = video.videoUrl
        val packageName = preferences.externalDownloaderSelection().get()

        try {
            val intent = Intent(Intent.ACTION_VIEW)
            val filename = provider.getEmbyEpisodeBaseName(download.anime, download.episode) + ".mp4"
            val dirPath = animeDir.filePath

            withUIContext {
                if (dirPath != null) {
                    context.copyToClipboard("Episode download location", dirPath)
                }
            }

            intent.setDataAndType(Uri.parse(url), "video/*")

            when {
                packageName.startsWith("idm.internet.download.manager") -> {
                    val headers = video.headers ?: (download.source as? HttpSource)?.headers
                    val bundle = Bundle()
                    headers?.let {
                        for (i in 0 until it.size) {
                            bundle.putString(it.name(i), it.value(i))
                        }
                    }

                    intent.apply {
                        putExtra("extra_filename", filename)
                        putExtra("extra_headers", bundle)
                        if (dirPath != null) {
                            putExtra("extra_path", dirPath)
                        }
                    }
                }
                packageName.startsWith("com.dv.adm") -> {
                    val headers = video.headers ?: (download.source as? HttpSource)?.headers
                    val bundle = Bundle()
                    headers?.let {
                        for (i in 0 until it.size) {
                            bundle.putString(it.name(i), it.value(i).replace("http", "h_ttp"))
                        }
                    }

                    intent.apply {
                        putExtra(
                            "com.dv.get.ACTION_LIST_ADD",
                            "${Uri.parse(url)}<info>$filename",
                        )
                        if (dirPath != null) {
                            putExtra("com.dv.get.ACTION_LIST_PATH", dirPath)
                        }
                        putExtra("android.media.intent.extra.HTTP_HEADERS", bundle)
                    }
                }
                else -> {
                    val headers = video.headers ?: (download.source as? HttpSource)?.headers
                    if (headers != null) {
                        val headersBundle = Bundle()
                        for (i in 0 until headers.size) {
                            headersBundle.putString(headers.name(i), headers.value(i))
                        }
                        intent.putExtra("android.media.intent.extra.HTTP_HEADERS", headersBundle)

                        val headersArray = Array(headers.size) { i -> "${headers.name(i)}: ${headers.value(i)}" }
                        intent.putExtra("headers", headersArray)
                    }

                    intent.apply {
                        putExtra("title", filename.substringBeforeLast('.'))
                        putExtra("filename", filename)
                        putExtra("extra_filename", filename)
                        if (dirPath != null) {
                            putExtra("extra_path", dirPath)
                            putExtra("com.dv.get.ext_dir", dirPath)
                        }
                    }
                }
            }

            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)

            val pm = context.packageManager
            if (packageName.isNotBlank() && packageName != "None" && isPackageInstalled(packageName)) {
                intent.setPackage(packageName)
                val resolveInfo = pm.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                if (resolveInfo.isNotEmpty()) {
                    val bestMatch = resolveInfo.find { it.activityInfo.name.contains("Editor", ignoreCase = true) }
                        ?: resolveInfo.find { it.activityInfo.name.contains("Add", ignoreCase = true) }
                        ?: resolveInfo.find { it.activityInfo.name.contains("Download", ignoreCase = true) }
                        ?: resolveInfo.first()
                    intent.component = ComponentName(bestMatch.activityInfo.packageName, bestMatch.activityInfo.name)
                }
            }

            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                intent.component = null
                val chooser = Intent.createChooser(intent, "Download with...")
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
            }

            download.status = Download.State.NOT_DOWNLOADED
            _queueState.update { it - download }
            store.remove(download)
            notifier.dismissProgress(download)

            delay(1500)
            return true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to launch external downloader: ${e.message}" }
            return false
        }
    }

    private suspend fun mergeChannels(
        partFiles: List<File>,
        outChannel: java.nio.channels.WritableByteChannel,
        download: Download,
        totalSizeOverride: Long = -1L,
    ) {
        val totalMergeSize = if (totalSizeOverride > 0) totalSizeOverride else partFiles.sumOf { it.length() }
        var mergedBytes = 0L
        var lastUpdate = System.currentTimeMillis()
        var fallbackBuffer: java.nio.ByteBuffer? = null

        partFiles.forEach { partFile ->
            if (partFile.exists()) {
                java.io.FileInputStream(partFile).use { inStream ->
                    val inChannel = inStream.channel
                    val size = inChannel.size()
                    var remaining = size
                    var position = 0L

                    while (remaining > 0) {
                        coroutineContext.ensureActive()
                        val toTransfer = Math.min(remaining, 4L * 1024 * 1024)

                        try {
                            val transferred = inChannel.transferTo(position, toTransfer, outChannel)
                            if (transferred <= 0) {
                                val buffer = fallbackBuffer ?: java.nio.ByteBuffer.allocateDirect(1024 * 1024).also { fallbackBuffer = it }
                                buffer.clear()
                                inChannel.position(position)
                                while (inChannel.read(buffer) > 0) {
                                    buffer.flip()
                                    outChannel.write(buffer)
                                    buffer.clear()
                                }
                                break
                            }
                            position += transferred
                            remaining -= transferred
                            mergedBytes += transferred
                        } catch (e: Exception) {
                            val buffer = fallbackBuffer ?: java.nio.ByteBuffer.allocateDirect(1024 * 1024).also { fallbackBuffer = it }
                            buffer.clear()
                            inChannel.position(position)
                            while (inChannel.read(buffer) > 0) {
                                buffer.flip()
                                outChannel.write(buffer)
                                buffer.clear()
                            }
                            mergedBytes += (size - position)
                            break
                        }

                        val now = System.currentTimeMillis()
                        if (now - lastUpdate > 500 && totalMergeSize > 0) {
                            download.progress = ((mergedBytes.toDouble() / totalMergeSize) * 100).toInt()
                            notifier.onProgressChange(download)
                            lastUpdate = now
                        }
                    }
                }
                partFile.delete()
            }
        }
    }

    private suspend fun ffmpegDownload(
        download: Download,
        sandboxDir: java.io.File,
        filename: String,
    ): java.io.File {
        val video = download.video!!
        val tmpFile = java.io.File(sandboxDir, "$filename.ffmpeg.tmp")
        val uniFile = UniFile.fromFile(tmpFile) ?: throw IOException("Failed to create temporary file for FFmpeg")
        val ffmpegFilename = uniFile.toFFmpegString(context)

        if (download.totalSize > 0) {
            checkFreeSpace(sandboxDir, (download.totalSize * 1.5).toLong())
        }

        val headers = getHeaders(video)
        val userAgent = headers["User-Agent"] ?: networkHelper.defaultUserAgentProvider()
        val headerString = headers
            .filter { !it.first.equals("User-Agent", ignoreCase = true) }
            .joinToString("") { "${it.first}: ${it.second}\r\n" }
        

        if (download.totalDuration <= 0L) {
            if (download.episode.totalSeconds > 0) {
                download.totalDuration = download.episode.totalSeconds
            } else if (video.timestamps.isNotEmpty()) {
                val maxTimestamp = video.timestamps.maxOfOrNull { it.end }?.toLong() ?: 0L
                if (maxTimestamp > 0) {
                    download.totalDuration = maxTimestamp
                }
            } else if (video.videoUrl.contains(".mpd")) {
                download.totalDuration = extractMpdDuration(video.videoUrl, headers)
            }
        }

        val host = Uri.parse(video.videoUrl).host ?: ""
        val dashThreads = calculateDynamicConcurrency(host).coerceIn(3, 16)
        val ffmpegOptions = getFFmpegOptions(video, headerString, userAgent, ffmpegFilename, dashThreads)

        download.status = Download.State.DOWNLOADING
        download.activeThreads = dashThreads
        notifier.onProgressChange(download)
        store.update(download)

        val logBuffer = StringBuilder()
        val logCallback = LogCallback { log ->
            val msg = log.message ?: ""
            if (download.totalDuration <= 0L) {
                synchronized(logBuffer) {
                    logBuffer.append(msg)
                    if (logBuffer.length > 2000) {
                        logBuffer.delete(0, 1000)
                    }
                    val match = Regex("""Duration:\s*(\d+):(\d+):(\d+\.?\d*)""").find(logBuffer.toString())
                    if (match != null) {
                        val (h, m, s) = match.destructured
                        val totalSec = h.toLong() * 3600 + m.toLong() * 60 + s.toDouble().toLong()
                        if (totalSec > 0) {
                            download.totalDuration = totalSec
                        }
                    }
                }
            }
            if (log.level <= Level.AV_LOG_WARNING) {
                logcat(LogPriority.ERROR) { "FFmpeg: $msg" }
            }
        }

        var lastUpdate = System.currentTimeMillis()
        val statCallback = StatisticsCallback { s ->
            val now = System.currentTimeMillis()
            val outTime = (s.time / 1000.0).toLong()

            if (download.totalDuration <= 0L) {
                if (download.episode.totalSeconds > 0) {
                    download.totalDuration = download.episode.totalSeconds
                } else {
                    download.totalDuration = 1440L
                }
            }

            download.update(s.size, -1L, false)

            if (download.totalDuration > 0 && outTime > 0) {
                val timeProgress = (100 * outTime / download.totalDuration).toInt().coerceIn(0, 99)
                if (timeProgress > download.progress) {
                    download.progress = timeProgress
                }
            }

            if (now - lastUpdate > 500L) {
                lastUpdate = now
                notifier.onProgressChange(download)
                store.update(download)
            }
        }

        return suspendCancellableCoroutine { continuation ->
            val session = FFmpegKit.executeWithArgumentsAsync(
                ffmpegOptions,
                {
                    if (ReturnCode.isSuccess(it.getReturnCode())) {
                        download.progress = 100
                        val finalFile = java.io.File(sandboxDir, "$filename.mkv")
                        if (!tmpFile.renameTo(finalFile)) {
                            tmpFile.copyTo(finalFile, overwrite = true)
                            tmpFile.delete()
                        }
                        continuation.resume(finalFile)
                    } else {
                        tmpFile.delete()
                        if (ReturnCode.isCancel(it.getReturnCode())) {
                            continuation.cancel()
                        } else {
                            continuation.resumeWithException(Exception("FFmpeg failed: ${it.getReturnCode()}"))
                        }
                    }
                },
                logCallback,
                statCallback,
            )
            continuation.invokeOnCancellation {
                session.cancel()
                tmpFile.delete()
            }
        }
    }
    
    private fun ensureFfmpegCaBundle(): String? {
        val caFile = File(context.cacheDir, "ffmpeg_cacert.pem")
        if (caFile.exists() && caFile.length() > 1024L) return caFile.absolutePath
        return runCatching {
            val tmf = javax.net.ssl.TrustManagerFactory.getInstance(
                javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm(),
            )
            tmf.init(null as java.security.KeyStore?)
            val x509Tm = tmf.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
            caFile.bufferedWriter(Charsets.UTF_8).use { writer ->
                x509Tm.acceptedIssuers.forEach { cert ->
                    val b64 = android.util.Base64.encodeToString(cert.encoded, android.util.Base64.DEFAULT)
                    writer.write("-----BEGIN CERTIFICATE-----\n")
                    writer.write(b64)
                    if (!b64.endsWith("\n")) writer.write("\n")
                    writer.write("-----END CERTIFICATE-----\n")
                }
            }
            caFile.absolutePath.takeIf { caFile.length() > 1024L }
        }.getOrNull()
    }

    private fun getFFmpegOptions(
        video: Video,
        headerString: String,
        userAgent: String,
        ffmpegFilename: String,
        threadCount: Int = 4,
    ): Array<String> {
        val caBundlePath = ensureFfmpegCaBundle()
        fun MutableList<String>.addNetworkOptions() {
            add("-allowed_extensions")
            add("ALL")
            add("-tls_verify")
            add("0")
            if (caBundlePath != null) {
                add("-ca_file")
                add(caBundlePath)
            }
            if (userAgent.isNotBlank()) {
                add("-user_agent")
                add(userAgent)
            }
            if (headerString.isNotBlank()) {
                add("-headers")
                add(headerString)
            }
            add("-reconnect")
            add("1")
            add("-reconnect_streamed")
            add("1")
            add("-reconnect_on_network_error")
            add("1")
            add("-reconnect_on_http_error")
            add("5xx")
            add("-reconnect_delay_max")
            add("5")
            add("-rw_timeout")
            add("15000000")
            add("-multiple_requests")
            add("1")
            add("-tcp_nodelay")
            add("1")
            add("-recv_buffer_size")
            add("1048576")
        }
        return buildList {
            add("-y")

            if (video.videoUrl.startsWith("http", ignoreCase = true)) {
                addNetworkOptions()
            }
            add("-thread_queue_size")
            add("4096")
            add("-i")
            add(video.videoUrl)

            video.audioTracks.forEach { track ->
                if (track.url.startsWith("http", ignoreCase = true)) {
                    addNetworkOptions()
                }
                add("-thread_queue_size")
                add("4096")
                add("-i")
                add(track.url)
            }

            add("-map")
            add("0:v")
            video.audioTracks.indices.forEach { index ->
                add("-map")
                add("${index + 1}:a")
            }
            add("-map")
            add("0:a?")

            add("-f")
            add("matroska")
            add("-c:v")
            add("copy")
            add("-c:a")
            add("copy")
            add("-reserve_index_space")
            add("100k")
            add("-max_interleave_delta")
            add("0")
            add("-cluster_size_limit")
            add("2097152")
            add("-threads")
            add(threadCount.toString())
            add("-filter_threads")
            add(threadCount.toString())

            video.audioTracks.forEachIndexed { i, t ->
                if (t.lang.isNotBlank()) {
                    add("-metadata:s:a:$i")
                    add("title=${t.lang}")
                }
            }

            add(ffmpegFilename)
        }.toTypedArray()
    }

    private fun extractMpdDuration(url: String, headers: okhttp3.Headers?): Long {
        return try {
            val req = Request.Builder().url(url).apply {
                if (headers != null) headers(headers)
            }.build()
            val body = networkHelper.client.newCall(req).execute().use { it.body?.string() } ?: return 0L
            val match = Regex("""mediaPresentationDuration="PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?""").find(body)
            if (match != null) {
                val (h, m, s) = match.destructured
                val hours = h.toLongOrNull() ?: 0L
                val mins = m.toLongOrNull() ?: 0L
                val secs = s.toDoubleOrNull()?.toLong() ?: 0L
                hours * 3600 + mins * 60 + secs
            } else {
                0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    private suspend fun nativeDashMuxDownload(download: Download, sandboxDir: java.io.File, filename: String): java.io.File = ffmpegDownload(download, sandboxDir, filename)

    private suspend fun torrentDownload(download: Download, sandboxDir: File, filename: String, destDir: UniFile? = null): UniFile {
        retry {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            TorrentServerService.start()
            TorrentServerService.wait(10)
        }
        val currentTorrent = retry {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            TorrentServerApi.addTorrent(
                link = download.video!!.videoUrl,
                title = download.video!!.quality,
                poster = "",
                data = "",
                save = false,
            )
        }
        var index = 0
        if (download.video!!.videoUrl.contains("index=")) {
            index = try {
                download.video!!.videoUrl.substringAfter("index=")
                    .substringBefore("&").toInt()
            } catch (_: Exception) {
                0
            }
        }
        val torrentUrl = TorrentServerUtils.getTorrentPlayLink(currentTorrent, index)
        download.video!!.videoUrl = torrentUrl
        return internalDownload(download, sandboxDir, filename)
    }

    private fun isNetworkConstraintFailed(): Boolean {
        val state = context.activeNetworkState()
        if (!state.isOnline) return true
        val requireWifi = preferences.downloadOnlyOverWifi().get()
        return requireWifi && !state.isWifi
    }

    private fun getNetworkConstraintErrorString(): String {
        val state = context.activeNetworkState()
        return if (!state.isOnline) {
            context.stringResource(MR.strings.download_notifier_no_network)
        } else {
            context.stringResource(MR.strings.download_notifier_text_only_wifi)
        }
    }

    companion object {
        const val TMP_DIR_SUFFIX = "_tmp"
        const val WARNING_NOTIF_TIMEOUT_MS = 30_000L
        const val EPISODES_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 10
        private const val DOWNLOADS_QUEUED_WARNING_THRESHOLD = 20
    }
}

private const val MIN_DISK_SPACE = 200L * 1024 * 1024

private data class RemuxResult(val file: UniFile, val extension: String)

private data class SidecarSubtitle(val file: File, val language: String, val extension: String) {
    val needsConversion: Boolean get() = extension == "vtt"

    val languageTag: String get() = subtitleLanguageTag(language)

    val displayTitle: String get() = subtitleDisplayTitle(language)

    val formatPriority: Int
        get() = when (extension) {
            "ass", "ssa" -> 0
            "srt" -> 1
            else -> 2
        }

    fun hasSubtitleSignature(): Boolean {
        val head = file.readHead(SUBTITLE_SIGNATURE_PROBE_BYTES)
        return when (extension) {
            "ass", "ssa" -> head.contains("[Script Info]") || head.contains("Dialogue:")
            "vtt" -> head.contains("WEBVTT") || head.contains("-->")
            else -> head.contains("-->")
        }
    }
}

private val SIDECAR_SUBTITLE_EXTENSIONS = setOf("ass", "ssa", "srt", "vtt")

private val SUBTITLE_LANGUAGE_TAGS = mapOf(
    "fr" to "fre", "fra" to "fre", "vf" to "fre", "vff" to "fre", "vostfr" to "fre", "french" to "fre",
    "en" to "eng", "eng" to "eng", "english" to "eng",
    "es" to "spa", "spa" to "spa", "spanish" to "spa",
    "de" to "ger", "deu" to "ger", "german" to "ger",
    "it" to "ita", "ita" to "ita", "italian" to "ita",
    "pt" to "por", "pt-br" to "por", "por" to "por", "portuguese" to "por",
    "ja" to "jpn", "jp" to "jpn", "jpn" to "jpn", "japanese" to "jpn",
    "ko" to "kor", "kor" to "kor",
    "ru" to "rus", "rus" to "rus",
    "ar" to "ara", "ara" to "ara",
    "zh" to "chi", "chi" to "chi",
    "hi" to "hin", "hin" to "hin",
)

private val ISO639_2_CODE = Regex("[a-z]{3}")

private fun collectSidecarSubtitles(sandboxDir: File, videoFilename: String): List<SidecarSubtitle> = sandboxDir
    .listFiles()
    .orEmpty()
    .filter { it.isFile && it.length() > 0L }
    .mapNotNull { it.toSidecarSubtitle(videoFilename) }
    .groupBy { it.language.lowercase() }
    .mapNotNull { (_, candidates) -> candidates.minByOrNull { it.formatPriority } }
    .sortedBy { it.language.lowercase() }

private fun File.toSidecarSubtitle(videoFilename: String): SidecarSubtitle? {
    val extension = name.substringAfterLast('.', "").lowercase()
    val suffix = name.removePrefix("$videoFilename.")
    val language = if (suffix.contains('.')) suffix.substringBeforeLast('.') else "und"
    val isSidecar = name.startsWith("$videoFilename.") && extension in SIDECAR_SUBTITLE_EXTENSIONS
    return if (isSidecar) SidecarSubtitle(this, language, extension).takeIf { it.hasSubtitleSignature() } else null
}

private fun subtitleLanguageTag(language: String): String {
    val key = language.trim().lowercase()
    return SUBTITLE_LANGUAGE_TAGS[key]
        ?: key.takeIf { ISO639_2_CODE.matches(it) }
        ?: "und"
}

private fun subtitleDisplayTitle(language: String): String {
    val label = language.trim().replace('\n', ' ').take(MAX_SUBTITLE_TITLE_LENGTH)
    return if (label.length <= SHORT_LANGUAGE_CODE_LENGTH) label.uppercase() else label
}

private fun File.readHead(byteCount: Int): String {
    val buffer = ByteArray(byteCount)
    val read = try {
        inputStream().use { it.read(buffer) }
    } catch (e: IOException) {
        logcat(LogPriority.DEBUG) { "Cannot probe subtitle header of $name: ${e.message}" }
        -1
    }
    return if (read > 0) String(buffer, 0, read, Charsets.ISO_8859_1) else ""
}

private fun hasSpaceForRemux(source: File, targetDir: File): Boolean {
    val stats = StatFs(targetDir.absolutePath)
    val available = stats.availableBlocksLong * stats.blockSizeLong
    return available > (source.length() * REMUX_SPACE_FACTOR).toLong() + MIN_DISK_SPACE
}

private fun buildRemuxArguments(
    source: File,
    output: File,
    subtitles: List<SidecarSubtitle>,
    convertedCodec: String,
): Array<String> = buildList {
    add("-hide_banner")
    add("-nostdin")
    add("-y")
    add("-i")
    add(source.absolutePath)

    subtitles.forEach { subtitle ->
        add("-i")
        add(subtitle.file.absolutePath)
    }

    add("-map")
    add("0:v")
    add("-map")
    add("0:a?")
    subtitles.indices.forEach { index ->
        add("-map")
        add("${index + 1}:0")
    }

    add("-c:v")
    add("copy")
    add("-c:a")
    add("copy")
    subtitles.forEachIndexed { index, subtitle ->
        add("-c:s:$index")
        add(if (subtitle.needsConversion) convertedCodec else "copy")
    }
    subtitles.forEachIndexed { index, subtitle ->
        add("-metadata:s:s:$index")
        add("language=${subtitle.languageTag}")
        add("-metadata:s:s:$index")
        add("title=${subtitle.displayTitle}")
    }

    add("-disposition:s:0")
    add("default")
    add("-f")
    add("matroska")
    add(output.absolutePath)
}.toTypedArray()

private const val SUBTITLE_SIGNATURE_PROBE_BYTES = 8 * 1024
private const val FULL_PROGRESS = 100
private const val REMUX_NOTIFY_INTERVAL_MS = 500L
private const val MILLIS_PER_SECOND = 1000L
private const val REMUX_SPACE_FACTOR = 1.1
private const val MAX_SUBTITLE_TITLE_LENGTH = 40
private const val SHORT_LANGUAGE_CODE_LENGTH = 3

internal fun String.isRemote(): Boolean {
    return startsWith("http", ignoreCase = true) ||
        startsWith("magnet:", ignoreCase = true) ||
        endsWith(".torrent", ignoreCase = true)
}

object BufferPool {
    private val pool = java.util.concurrent.ArrayBlockingQueue<ByteArray>(128)
    fun obtain(): ByteArray = pool.poll() ?: ByteArray(256 * 1024)
    fun recycle(buffer: ByteArray) {
        pool.offer(buffer)
    }
}
