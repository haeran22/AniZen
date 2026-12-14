package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.anime.AnimeSeasonStore
import eu.kanade.tachiyomi.util.size
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.episode.model.Episode
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.source.localanime.io.LocalAnimeSourceFileSystem
import tachiyomi.source.localanime.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale
import kotlin.math.floor

/**
 * This class is used to provide the directories where the downloads should be saved.
 * It uses the following path scheme: /<root downloads dir>/<source name>/<anime>/<episode>
 *
 * @param context the application context.
 */
class DownloadProvider(
    private val context: Context,
    private val storageManager: StorageManager = Injekt.get(),
    // AM (FILE_SIZE) -->
    private val localFileSystem: LocalAnimeSourceFileSystem = Injekt.get(),
    // <-- AM (FILE_SIZE)
) {

    private val downloadsDir: UniFile?
        get() = storageManager.getDownloadsDirectory()

    private val dirMutex = Mutex()
    private val animeDirCache = android.util.LruCache<String, UniFile>(100)

    /**
     * Returns the download directory for an anime. For internal use only.
     *
     * @param animeTitle the title of the anime to query.
     * @param source the source of the anime.
     */
    suspend fun getAnimeDir(animeTitle: String, source: Source): UniFile {
        val cacheKey = "${source.id}_$animeTitle"
        animeDirCache.get(cacheKey)?.let {
            if (it.exists()) return it else animeDirCache.remove(cacheKey)
        }

        try {
            return dirMutex.withLock {
                val dir = downloadsDir!!
                    .createDirectory(getSourceDirName(source))!!
                    .createDirectory(getAnimeDirName(animeTitle))!!
                animeDirCache.put(cacheKey, dir)
                dir
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Invalid download directory" }
            throw Exception(
                context.stringResource(
                    MR.strings.invalid_location,
                    downloadsDir?.displayablePath ?: "",
                ),
            )
        }
    }

    /**
     * Returns the download directory for a source if it exists.
     *
     * @param source the source to query.
     */
    fun findSourceDir(source: Source): UniFile? {
        if (source.isLocal()) {
            return localFileSystem.getBaseDirectory()
        }
        return downloadsDir?.findFile(getSourceDirName(source))
    }

    /**
     * Returns the download directory for an anime if it exists.
     *
     * @param animeTitle the title of the anime to query.
     * @param source the source of the anime.
     */
    fun findAnimeDir(animeTitle: String, source: Source): UniFile? {
        val cacheKey = "${source.id}_$animeTitle"
        animeDirCache.get(cacheKey)?.let {
            if (it.exists()) return it else animeDirCache.remove(cacheKey)
        }

        val dir = if (source.isLocal()) {
            localFileSystem.getAnimeDirectory(animeTitle)
        } else {
            val sourceDir = findSourceDir(source)
            sourceDir?.findFile(getAnimeDirName(animeTitle))
        }

        if (dir != null) {
            animeDirCache.put(cacheKey, dir)
        }
        return dir
    }

    /**
     * Genera el nombre base estilo Emby: "Nombre del Anime S01E01"
     */
     fun getEmbyEpisodeBaseName(
        anime: Anime,
        episode: Episode,
        seasonOverride: Int? = null,
    ): String {
        val seasonNum = (seasonOverride ?: AnimeSeasonStore.getSeason(context, anime)).coerceAtLeast(1)
        val seasonStr = String.format(Locale.US, "S%02d", seasonNum)
        val epNum = episode.episodeNumber.toDouble()
        val epStr = if (epNum >= 0.0) {
            val whole = floor(epNum).toInt()
            val frac = epNum - whole
            if (frac > 0.001) {
                val decimalPart = String.format(Locale.US, "%.2f", epNum).substringAfter('.').trimEnd('0')
                String.format(Locale.US, "E%02d.%s", whole, decimalPart)
            } else {
                String.format(Locale.US, "E%02d", whole)
            }
        } else {
            sanitizeEpisodeName(episode.name)
        }
        val cleanTitle = anime.ogTitle.ifBlank { anime.title }
        return DiskUtil.buildValidFilename("$cleanTitle $seasonStr$epStr")
    }

    fun getEmbyEpisodeBaseName(
        animeTitle: String,
        episodeNumber: Double,
        episodeName: String,
        seasonNumber: Int = 1,
    ): String {
        val seasonStr = String.format(Locale.US, "S%02d", seasonNumber.coerceAtLeast(1))
        val epStr = if (episodeNumber >= 0.0) {
            val whole = floor(episodeNumber).toInt()
            val frac = episodeNumber - whole
            if (frac > 0.001) {
                val decimalPart = String.format(Locale.US, "%.2f", episodeNumber).substringAfter('.').trimEnd('0')
                String.format(Locale.US, "E%02d.%s", whole, decimalPart)
            } else {
                String.format(Locale.US, "E%02d", whole)
            }
        } else {
            sanitizeEpisodeName(episodeName)
        }
        return DiskUtil.buildValidFilename("$animeTitle $seasonStr$epStr")
    }

    fun findEpisodeSubtitleFiles(animeDir: UniFile, videoBaseName: String): List<UniFile> {
        val prefix = videoBaseName.lowercase(Locale.US)
        return animeDir.listFiles().orEmpty()
            .filter { file ->
                if (!file.isFile) return@filter false
                val name = file.name.orEmpty().lowercase(Locale.US)
                val isSub = name.endsWith(".srt") || name.endsWith(".ass") || name.endsWith(".vtt")
                isSub && (name.startsWith("$prefix.") || name == "$prefix.srt" || name == "$prefix.ass" || name == "$prefix.vtt")
            }
    }

    /**
     * Returns the download directory or flat file for an episode if it exists.
     */
    fun findEpisodeDir(
        episodeName: String,
        episodeScanlator: String?,
        animeTitle: String,
        source: Source,
        episodeNumber: Double = -1.0,
        seasonNumber: Int = 1,
    ): UniFile? {
        val animeDir = findAnimeDir(animeTitle, source) ?: return null
        if (source.isLocal()) {
            return animeDir.listFiles().orEmpty().find { it.nameWithoutExtension == episodeName }
        }

        val allFiles = animeDir.listFiles().orEmpty()
        val videoExts = listOf(".mp4", ".mkv", ".webm", ".avi")

        // 1. Buscar archivo plano estilo Emby: "Nombre SxxExx.mp4/mkv"
        val embyBase = getEmbyEpisodeBaseName(animeTitle, episodeNumber, episodeName, seasonNumber)
        val embyFile = allFiles.firstOrNull { file ->
            file.isFile && videoExts.any { ext -> file.name.equals("$embyBase$ext", ignoreCase = true) }
        }
        if (embyFile != null) return embyFile

        // 2. Buscar archivo plano anterior: "Nombre - Episodio.mp4/mkv"
        val legacyFlatBase = getEpisodeFileBaseName(animeTitle, episodeName)
        val legacyFlatFile = allFiles.firstOrNull { file ->
            file.isFile && videoExts.any { ext -> file.name.equals("$legacyFlatBase$ext", ignoreCase = true) }
        }
        if (legacyFlatFile != null) return legacyFlatFile

        // 3. Buscar carpeta clásica por episodio
        val exact = getValidEpisodeDirNames(episodeName, episodeScanlator).asSequence()
            .mapNotNull { animeDir.findFile(it) }
            .firstOrNull { it.hasPlayableVideo() }
        if (exact != null) return exact

        // 4. Fallback por coincidencia de número de episodio en el nombre
        if (episodeNumber >= 0.0) {
            return allFiles.firstOrNull { file ->
                if (!file.hasPlayableVideo()) return@firstOrNull false
                val name = file.name ?: return@firstOrNull false
                parseEpisodeNumberFromDir(animeTitle, name, episodeScanlator) == episodeNumber
            }
        }
        return null
    }

           fun findEpisodeDirs(episodes: List<Episode>, anime: Anime, source: Source): Pair<UniFile?, List<UniFile>> {
        val animeDir = findAnimeDir(if (source.isLocal()) anime.url else anime.ogTitle, source)
            ?: return null to emptyList()
        val rootFiles = animeDir.listFiles().orEmpty().toList()
        val seasonSubdirs = rootFiles.filter { it.isDirectory }
        val allFiles = rootFiles + seasonSubdirs.flatMap { it.listFiles().orEmpty().toList() }
        val filesByName = allFiles.associateBy { it.name }
        val videoExts = listOf(".mp4", ".mkv", ".webm", ".avi")
        val seasonNum = AnimeSeasonStore.getSeason(context, anime)

        if (source.isLocal()) {
            return animeDir to episodes.mapNotNull { episode ->
                val filenameFromUrl = episode.url.split('/').lastOrNull()
                val fileByUrl = filenameFromUrl?.let { filesByName[it] }
                fileByUrl ?: allFiles.find { it.nameWithoutExtension == episode.name }
            }
        }

        return animeDir to episodes.flatMap { episode ->
            // 1. Archivo plano estilo Emby (prioriza seasonNum real, ej. S03, y luego fallback a S01)
            val seasonsToTry = listOf(seasonNum, 1).distinct()
            val titlesToTry = listOf(anime.ogTitle, anime.title).distinct()
            val embyBases = titlesToTry.flatMap { title ->
                seasonsToTry.map { sNum ->
                    getEmbyEpisodeBaseName(title, episode.episodeNumber, episode.name, sNum)
                }
            }.distinct()

            val embyFile = embyBases.firstNotNullOfOrNull { base ->
                videoExts.firstNotNullOfOrNull { ext -> filesByName["$base$ext"] }
                    ?: allFiles.firstOrNull { f -> f.isFile && videoExts.any { ext -> f.name.equals("$base$ext", ignoreCase = true) } }
            }
            if (embyFile != null) return@flatMap listOf(embyFile)

            // 2. Archivo plano anterior
            val legacyBase = getEpisodeFileBaseName(anime.ogTitle, episode.name)
            val legacyFile = videoExts.firstNotNullOfOrNull { ext -> filesByName["$legacyBase$ext"] }
            if (legacyFile != null) return@flatMap listOf(legacyFile)

            // 3. Carpeta clásica por episodio
            val exact = getValidEpisodeDirNames(episode.name, episode.scanlator).firstNotNullOfOrNull { filesByName[it] }
            if (exact != null) return@flatMap listOf(exact)

            // 4. Fallback por temporada + número exacto (ej. S03E01)
            if (episode.isRecognizedNumber) {
                val epInt = episode.episodeNumber.toInt()
                val epTag = "E" + epInt.toString().padStart(2, '0')
                val seasonTag = "S" + seasonNum.toString().padStart(2, '0')
                val fullTag = "$seasonTag$epTag"

                listOfNotNull(
                    // Primero busca coincidencia exacta con su temporada (S03E01)
                    allFiles.firstOrNull { file ->
                        file.hasPlayableVideo() && file.name?.contains(fullTag, ignoreCase = true) == true
                    }
                        // Si no tiene etiqueta de temporada, busca por parser estándar
                        ?: allFiles.firstOrNull { file ->
                            if (!file.hasPlayableVideo()) return@firstOrNull false
                            val name = file.name ?: return@firstOrNull false
                            parseEpisodeNumberFromDir(anime.ogTitle, name, episode.scanlator) == episode.episodeNumber
                        },
                )
                  } else {
                emptyList()
            }
        }
    }

    /**
     * Returns the download directory name for a source.
     */
    fun getSourceDirName(source: Source): String {

        return DiskUtil.buildValidFilename(source.toString())
    }

    /**
     * Returns the download directory name for an anime.
     */
    fun getAnimeDirName(animeTitle: String): String {
        return DiskUtil.buildValidFilename(animeTitle)
    }

    /**
     * Returns the episode directory name for an episode.
     */
    fun getEpisodeDirName(episodeName: String, episodeScanlator: String?): String {
        val newEpisodeName = sanitizeEpisodeName(episodeName)
        return DiskUtil.buildValidFilename(
            when {
                !episodeScanlator.isNullOrBlank() -> "${episodeScanlator}_$newEpisodeName"
                else -> newEpisodeName
            },
        )
    }

    fun getEpisodeFileBaseName(animeTitle: String, episodeName: String): String {
        return DiskUtil.buildValidFilename("$animeTitle - ${sanitizeEpisodeName(episodeName)}")
    }

    private fun sanitizeEpisodeName(episodeName: String): String {
        return episodeName.ifBlank {
            "Episode"
        }
    }

    fun getOldEpisodeDirName(episodeName: String, episodeScanlator: String?): String {
        return DiskUtil.buildValidFilename(
            when {
                episodeScanlator != null -> "${episodeScanlator}_$episodeName"
                else -> episodeName
            },
        )
    }

    fun isEpisodeDirNameChanged(oldEpisode: Episode, newEpisode: Episode): Boolean {
        return oldEpisode.name != newEpisode.name ||
            oldEpisode.scanlator?.takeIf { it.isNotBlank() } != newEpisode.scanlator?.takeIf { it.isNotBlank() }
    }

       fun getValidEpisodeDirNames(episodeName: String, episodeScanlator: String?): List<String> {
        val episodeDirName = getEpisodeDirName(episodeName, episodeScanlator)
        val oldEpisodeDirName = getOldEpisodeDirName(episodeName, episodeScanlator)
        return listOf(episodeDirName, oldEpisodeDirName)
    }

    // AM (FILE_SIZE) -->
    fun getEpisodeFileSize(
        episodeName: String,
        episodeUrl: String?,
        episodeScanlator: String?,
        animeTitle: String,
        source: Source?,
        episodeNumber: Double = -1.0,
    ): Long? {
        if (source == null) return null
        return if (source.isLocal()) {
            val (animeDirName, relativePath) = episodeUrl?.split('/', limit = 2) ?: return null
            var currentFile = localFileSystem.getBaseDirectory()?.findFile(animeDirName)
            for (segment in relativePath.split('/')) {
                if (segment.isNotEmpty()) {
                    currentFile = currentFile?.findFile(segment)
                }
            }
            currentFile?.size()
        } else {
            findEpisodeDir(episodeName, episodeScanlator, animeTitle, source, episodeNumber)?.size()
        }
    }
    // <-- AM (FILE_SIZE)
}
