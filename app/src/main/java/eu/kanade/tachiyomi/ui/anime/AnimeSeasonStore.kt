package eu.kanade.tachiyomi.ui.anime

import android.content.Context
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.storage.nameWithoutExtension
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import tachiyomi.core.metadata.tachiyomi.AnimeDetails
import tachiyomi.domain.anime.model.Anime
import tachiyomi.source.localanime.io.LocalAnimeSourceFileSystem
import tachiyomi.source.localanime.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

object AnimeSeasonStore {
    private const val PREFS_NAME = "anime_season_prefs"
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun getSeason(context: Context, anime: Anime): Int {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getInt("season_${anime.id}", -1)
        if (saved > 0) return saved

        if (anime.isLocal()) {
            val fromJson = readSeasonFromDetailsJson(anime.url)
            if (fromJson != null && fromJson > 0) {
                prefs.edit().putInt("season_${anime.id}", fromJson).apply()
                return fromJson
            }
        }
              return anime.seasonNumber?.toInt()?.takeIf { it > 0 }
          ?: if (anime.source == tachiyomi.source.localanime.LocalAnimeSource.PELIS_ID) 1000 else 1

    }

    fun setSeason(context: Context, anime: Anime, season: Int) {
        val validSeason = season.coerceAtLeast(1)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt("season_${anime.id}", validSeason)
            .apply()

        if (anime.isLocal()) {
            writeSeasonToDetailsJson(anime.url, validSeason)
        }
    }

    fun readSeasonFromDetailsJson(animeUrl: String): Int? {
        return runCatching {
            val fileSystem: LocalAnimeSourceFileSystem = Injekt.get()
            val detailsFile = fileSystem.getFilesInAnimeDirectory(animeUrl)
                .firstOrNull { it.extension == "json" && (it.nameWithoutExtension == "details" || it.nameWithoutExtension == "info") }
                ?: return null
            detailsFile.openInputStream().use { stream ->
                json.decodeFromStream<AnimeDetails>(stream).season
            }
        }.getOrNull()
    }

    fun writeSeasonToDetailsJson(animeUrl: String, season: Int) {
        runCatching {
            val fileSystem: LocalAnimeSourceFileSystem = Injekt.get()
            val animeDir = fileSystem.getAnimeDirectory(animeUrl) ?: return
            val existingFile = fileSystem.getFilesInAnimeDirectory(animeUrl)
                .firstOrNull { it.extension == "json" && (it.nameWithoutExtension == "details" || it.nameWithoutExtension == "info") }

            val currentDetails = existingFile?.let { file ->
                runCatching {
                    file.openInputStream().use { json.decodeFromStream<AnimeDetails>(it) }
                }.getOrNull()
            } ?: AnimeDetails()

            val updatedDetails = AnimeDetails(
                title = currentDetails.title,
                author = currentDetails.author,
                artist = currentDetails.artist,
                description = currentDetails.description,
                genre = currentDetails.genre,
                status = currentDetails.status,
                season = season,
            )

            val targetFile = existingFile ?: animeDir.createFile("details.json") ?: return
            targetFile.openOutputStream().use { out ->
                json.encodeToStream(updatedDetails, out)
            }
        }
    }
}
