package eu.kanade.tachiyomi.ui.anime

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.SAnime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.metadata.tachiyomi.EpisodeDetails
import tachiyomi.domain.anime.model.Anime
import tachiyomi.source.localanime.io.LocalAnimeSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import kotlin.math.max

object LocalMetadataFetcher {

    const val DEFAULT_TMDB_API_KEY = "1bde811060837749f3097f353c9b3a85"
    private const val TVDB_PUBLIC_KEY = "5476e702-85aa-45fd-a8da-e74df3840baf"
    private var cachedTvdbToken: String? = null
    private val COLLECTION_WORD_REGEX = Regex("""(?i)\b(collection|colecci[oó]n|trilogy|trilog[ií]a|saga|franchise|franquicia|anthology|antolog[ií]a)\b""")

    data class TmdbSearchItem(
        val id: Int,
        val mediaType: String,
        val title: String,
        val originalTitle: String,
        val year: String,
        val posterUrl: String?,
    )

    data class TmdbSeasonInfo(
        val seasonNumber: Int,
        val name: String,
        val episodeCount: Int,
    )

    data class CoverCandidate(
        val url: String,
        val source: String, // "TMDB", "TVDB", "Bangumi"
        val lang: String,   // "en", "es", "ja", "neutral"
    )

    data class ResolvedMetadata(
        val titleRomaji: String,
        val titleEs: String,
        val titleNative: String,
        val author: String,
        val studio: String,
        val description: String,
        val genres: List<String>,
        val status: Int,
        val bangumiId: Int?,
        val bangumiCoverUrl: String?,
        val tmdbCoverUrl: String?,
        val tvdbCoverUrl: String? = null,
        val coverCandidates: List<CoverCandidate> = emptyList(),
        val seasons: List<TmdbSeasonInfo>,
        val selectedSeason: Int,
        val episodes: List<EpisodeDetails>,
    )

    private data class TvdbEpisodeInfo(
        val name: String?,
        val overview: String?,
        val aired: String?,
    )

       private data class TvdbListMetadata(
        val coverUrl: String?,
        val overviewEs: String?,
        val coverUrls: List<String> = listOfNotNull(coverUrl),
    )


    private val client by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }
    private val defaultFileSystem by lazy { Injekt.get<LocalAnimeSourceFileSystem>() }

    private fun resolveAnimeDir(anime: Anime): UniFile? {
        val sourceManager = Injekt.get<tachiyomi.domain.source.service.SourceManager>()
        val localSource = sourceManager.get(anime.source) as? tachiyomi.source.localanime.LocalAnimeSource
        return (localSource?.fileSystem ?: defaultFileSystem).getAnimeDirectory(anime.url)
    }

    private val json by lazy {
        Json {
            ignoreUnknownKeys = true
            prettyPrint = true
            encodeDefaults = false
        }
    }

      suspend fun searchTmdb(
        query: String,
        mediaType: String,
        language: String,
        apiKey: String = DEFAULT_TMDB_API_KEY,
    ): List<TmdbSearchItem> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim().ifEmpty { DEFAULT_TMDB_API_KEY }
        val normalizedType = when (mediaType.lowercase().trim()) {
            "movie", "pelicula", "película" -> "movie"
            "collection", "coleccion", "colección" -> "collection"
            else -> "tv"
        }
               val url = okhttp3.HttpUrl.Builder()
            .scheme("https")
            .host("api." + "themoviedb.org")
            .addPathSegments("3/search/$normalizedType")
            .addQueryParameter("api_key", cleanKey)
            .addQueryParameter("language", language)
            .addQueryParameter("query", query.trim())
            .addQueryParameter("include_adult", "false")
            .build()


        val root = executeGetJson(url.toString()) ?: return@withContext emptyList()
        val results = root["results"]?.jsonArray ?: return@withContext emptyList()
        val fallbackPosters: Map<Int, String> = if (language == "es-MX" && results.any {
                it.jsonObject["poster_path"]?.jsonPrimitive?.content.let { p -> p.isNullOrBlank() || p == "null" }
            }
        ) {
            val esUrl = url.newBuilder().setQueryParameter("language", "es-ES").build()
            executeGetJson(esUrl.toString())?.get("results")?.jsonArray?.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val path = obj["poster_path"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
                    ?: return@mapNotNull null
                id to path
            }?.toMap().orEmpty()
        } else {
            emptyMap()
        }


        results.take(15).mapNotNull { el ->
            val obj = el.jsonObject
            val id = obj["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val isTv = normalizedType == "tv"
            val title = obj[if (isTv) "name" else "title"]?.jsonPrimitive?.content.orEmpty()
            val orig = obj[if (isTv) "original_name" else "original_title"]?.jsonPrimitive?.content.orEmpty()
            val date = obj[if (isTv) "first_air_date" else "release_date"]?.jsonPrimitive?.content.orEmpty()
            val posterPath = obj["poster_path"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
                ?: fallbackPosters[id]

            TmdbSearchItem(
                id = id,
                mediaType = normalizedType,
                title = title,
                originalTitle = orig,
                year = if (date.length >= 4) date.substring(0, 4) else "—",
                posterUrl = posterPath?.let { "https://" + "image." + "tmdb.org/t/p/w342" + it },
            )
        }
    }

    suspend fun fetchFullMetadata(
        tmdbId: Int,
        mediaType: String,
        language: String,
        seasonNumber: Int?,
        manualBangumiQuery: String? = null,
        apiKey: String = DEFAULT_TMDB_API_KEY,
        preferTvdbEpisodes: Boolean = true,
    ): ResolvedMetadata? = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim().ifEmpty { DEFAULT_TMDB_API_KEY }
        val isMovie = mediaType == "movie" || mediaType == "collection"

        val baseUrl = "https://api.themoviedb.org/3/$mediaType/$tmdbId".toHttpUrl().newBuilder()
           .addQueryParameter("api_key", cleanKey)
            .addQueryParameter("language", language)
            .addQueryParameter("append_to_response", "external_ids,images,credits")
            .addQueryParameter("include_image_language", "en,es,ja,null")
            .build()

        val data = executeGetJson(baseUrl.toString()) ?: return@withContext null

        val tvdbId = data["external_ids"]?.jsonObject?.get("tvdb_id")?.jsonPrimitive?.intOrNull
        val isTmdbMovie = mediaType == "movie"
        val titleKey = if (isTmdbMovie) "title" else "name"
        val origTitle = data[if (isTmdbMovie) "original_title" else "original_name"]?.jsonPrimitive?.content.orEmpty()
        val esTitle = data[titleKey]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
            ?: (if (language != "es-ES") executeGetJson(baseUrl.newBuilder().setQueryParameter("language", "es-ES").build().toString())?.get(titleKey)?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" } else null)
            ?: executeGetJson(baseUrl.newBuilder().setQueryParameter("language", "en-US").build().toString())?.get(titleKey)?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
            ?: origTitle

        var genres = data["genres"]?.jsonArray?.mapNotNull {
            it.jsonObject["name"]?.jsonPrimitive?.content
        }.orEmpty()
        var isAnimation = data["genres"]?.jsonArray?.any {
            it.jsonObject["id"]?.jsonPrimitive?.intOrNull == 16
        } == true

        var overview = data["overview"]?.jsonPrimitive?.content.orEmpty()
        val tmdbCreators = data["created_by"]?.jsonArray?.mapNotNull {
            it.jsonObject["name"]?.jsonPrimitive?.content?.takeIf { n -> n.isNotBlank() }
        }?.joinToString(", ").orEmpty()

        val tmdbDirectors = data["credits"]?.jsonObject?.get("crew")?.jsonArray
            ?.mapNotNull { el ->
                val obj = el.jsonObject
                val job = obj["job"]?.jsonPrimitive?.content
                if (job == "Director") {
                    obj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
            ?.distinct()
            ?.joinToString(", ")
            .orEmpty()

        var tmdbAuthorFallback = tmdbDirectors.ifBlank { tmdbCreators }

        if (overview.isBlank() && language != "es-ES") {
            val fbUrl = okhttp3.HttpUrl.Builder()
                .scheme("https")
                .host("api." + "themoviedb.org")
                .addPathSegments("3/$mediaType/$tmdbId")
                .addQueryParameter("api_key", cleanKey)
                .addQueryParameter("language", "es-ES")
                .build()
            overview = executeGetJson(fbUrl.toString())?.get("overview")?.jsonPrimitive?.content.orEmpty()
        }

        var tmdbStudios = if (isMovie) {
            data["production_companies"]?.jsonArray?.mapNotNull {
                it.jsonObject["name"]?.jsonPrimitive?.content
            }?.joinToString(", ").orEmpty()
        } else {
            (data["production_companies"]?.jsonArray ?: data["networks"]?.jsonArray)
                ?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }
                ?.joinToString(", ").orEmpty()
        }

        if (mediaType == "collection" && (genres.isEmpty() || tmdbAuthorFallback.isBlank() || tmdbStudios.isBlank())) {
            val parts = data["parts"]?.jsonArray
                ?.mapNotNull { it as? JsonObject }
                ?.sortedBy { part ->
                    part["release_date"]?.jsonPrimitive?.content
                        ?.takeIf { it.isNotBlank() && it != "null" }
                        ?: "9999-12-31"
                }
                .orEmpty()

            val collectedGenres = LinkedHashSet<String>()
            val collectedDirectors = LinkedHashSet<String>()
            val collectedStudios = LinkedHashSet<String>()
            var detectedAnimation = isAnimation

            for (part in parts) {
                val partId = part["id"]?.jsonPrimitive?.intOrNull ?: continue
                val movieUrl = okhttp3.HttpUrl.Builder()
                    .scheme("https")
                    .host("api." + "themoviedb.org")
                    .addPathSegments("3/movie/$partId")
                    .addQueryParameter("api_key", cleanKey)
                    .addQueryParameter("language", language)
                    .addQueryParameter("append_to_response", "credits")
                    .build()
                val movieData = executeGetJson(movieUrl.toString()) ?: continue

                movieData["genres"]?.jsonArray?.forEach { el ->
                    val gObj = el.jsonObject
                    if (gObj["id"]?.jsonPrimitive?.intOrNull == 16) {
                        detectedAnimation = true
                    }
                    gObj["name"]?.jsonPrimitive?.content
                        ?.takeIf { it.isNotBlank() }
                        ?.let { collectedGenres.add(it) }
                }

                movieData["credits"]?.jsonObject?.get("crew")?.jsonArray?.forEach { el ->
                    val cObj = el.jsonObject
                    if (cObj["job"]?.jsonPrimitive?.content == "Director") {
                        cObj["name"]?.jsonPrimitive?.content
                            ?.takeIf { it.isNotBlank() }
                            ?.let { collectedDirectors.add(it) }
                    }
                }

                movieData["production_companies"]?.jsonArray?.forEach { el ->
                    el.jsonObject["name"]?.jsonPrimitive?.content
                        ?.takeIf { it.isNotBlank() }
                        ?.let { collectedStudios.add(it) }
                }
            }

            if (genres.isEmpty() && collectedGenres.isNotEmpty()) {
                genres = collectedGenres.toList()
                isAnimation = detectedAnimation
            }
            if (tmdbAuthorFallback.isBlank() && collectedDirectors.isNotEmpty()) {
                tmdbAuthorFallback = collectedDirectors.joinToString(", ")
            }
            if (tmdbStudios.isBlank() && collectedStudios.isNotEmpty()) {
                tmdbStudios = collectedStudios.joinToString(", ")
            }
        }

        val baseStatus = mapStatusToAniZen(data["status"]?.jsonPrimitive?.content, isMovie)
        val tmdbCoverCandidates = data["images"]?.jsonObject?.get("posters")?.jsonArray
            ?.mapNotNull { el ->
                val obj = el.jsonObject
                val path = obj["file_path"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
                    ?: return@mapNotNull null
                val rawLang = obj["iso_639_1"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
                val lang = when (rawLang) {
                    "en" -> "en"
                    "es" -> "es"
                    "ja" -> "ja"
                    null -> "neutral"
                    else -> rawLang
                }
                CoverCandidate(
                    url = "https://image.tmdb.org/t/p/original$path",
                    source = "TMDB",
                    lang = lang,
                )
            }
            ?.sortedBy {
                when (it.lang) {
                    "en" -> 0
                    "neutral" -> 1
                    "es" -> 2
                    else -> 3
                }
            }
            ?: emptyList()

        val fallbackSeriesPoster = data["poster_path"]?.jsonPrimitive?.content
            ?.takeIf { it.isNotBlank() && it != "null" }
            ?.let { "https://image.tmdb.org/t/p/original$it" }

        val seriesPoster = tmdbCoverCandidates.firstOrNull { it.lang == "en" }?.url
            ?: tmdbCoverCandidates.firstOrNull()?.url
            ?: fallbackSeriesPoster

        val validSeasons = if (!isMovie) {
            data["seasons"]?.jsonArray?.mapNotNull { sEl ->
                val sObj = sEl.jsonObject
                val sNum = sObj["season_number"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val epCount = sObj["episode_count"]?.jsonPrimitive?.intOrNull ?: 0
                if (epCount <= 0) return@mapNotNull null
                TmdbSeasonInfo(
                    seasonNumber = sNum,
                    name = sObj["name"]?.jsonPrimitive?.content ?: "Temporada $sNum",
                    episodeCount = epCount,
                )
            }.orEmpty()
        } else {
            emptyList()
        }

        val targetSeason = if (isMovie) {
            1
        } else {
            seasonNumber?.takeIf { s -> validSeasons.any { it.seasonNumber == s } }
                ?: validSeasons.firstOrNull { it.seasonNumber == 1 }?.seasonNumber
                ?: validSeasons.firstOrNull()?.seasonNumber
                ?: 1
        }

        val baseAni = if (isAnimation) fetchAniListMedia(listOf(origTitle, esTitle)) else null
        val baseRomaji = baseAni?.romaji ?: origTitle.ifBlank { esTitle }
        val baseNative = baseAni?.native ?: origTitle
        val baseAniStudio = baseAni?.studio.orEmpty()
        val baseAniAuthor = baseAni?.author.orEmpty()

        val tmdbApiBase = "https://api.themoviedb.org/3"
        val tmdbImgBase = "https://image.tmdb.org/t/p/original"

        if (isMovie || validSeasons.isEmpty()) {
            val isCollection = mediaType == "collection" ||
                COLLECTION_WORD_REGEX.containsMatchIn(esTitle) ||
                COLLECTION_WORD_REGEX.containsMatchIn(origTitle)

                val enCollectionTitle = if (isCollection) {
                val enColUrl = baseUrl.newBuilder()
                    .setQueryParameter("language", "en-US")
                    .removeAllQueryParameters("append_to_response")
                    .removeAllQueryParameters("include_image_language")
                    .build()
                val enJson = executeGetJson(enColUrl.toString())
                (enJson?.get("name") ?: enJson?.get("title"))?.jsonPrimitive?.content
                    ?.takeIf { it.isNotBlank() && it != "null" }
                    .orEmpty()
            } else {
                ""
            }

            val tvdbListMeta = if (isCollection) {
                fetchTvdbCollectionListMetadata(listOf(enCollectionTitle, origTitle, esTitle, baseRomaji))
            } else {
                null
            }

                       val releaseYear = data["release_date"]?.jsonPrimitive?.content
                ?.takeIf { it.length >= 4 && it != "null" }?.substring(0, 4)

            val tvdbOverviewEs = tvdbListMeta?.overviewEs?.takeIf { it.isNotBlank() }
                ?: if (!isCollection) {
                    fetchTvdbMovieOverviewSpanish(
                        tvdbId = tvdbId,
                        queries = listOf(esTitle, origTitle, baseRomaji),
                        year = releaseYear,
                    )
                } else {
                    null
                }

            val finalMovieDescription = tvdbOverviewEs?.takeIf { it.isNotBlank() } ?: overview
            val tvdbListCover = tvdbListMeta?.coverUrl?.takeIf { it.isNotBlank() }

            val tvdbPosters = if (!isCollection) {
                fetchTvdbPosterCandidates(
                    entityType = "movies",
                    tvdbId = tvdbId,
                    queries = listOf(origTitle, esTitle, baseRomaji),
                    year = releaseYear,
                )
            } else {
                tvdbListMeta?.coverUrls
                    .orEmpty()
                    .filter { it.isNotBlank() }
                    .map { url -> CoverCandidate(url = url, source = "TVDB", lang = "en") }
            }



            val tvdbCover = tvdbListCover
                ?: tvdbPosters.firstOrNull { it.lang == "en" }?.url
                ?: tvdbPosters.firstOrNull()?.url

            val movieEpisodes = if (isMovie) {
                val enUrl = "$tmdbApiBase/movie/$tmdbId".toHttpUrl().newBuilder()
                    .addQueryParameter("api_key", cleanKey)
                    .addQueryParameter("language", "en-US")
                    .build()
                val enData = executeGetJson(enUrl.toString())
                val enTitle = enData?.get("title")?.jsonPrimitive?.content
                    ?.takeIf { it.isNotBlank() && it != "null" }
                    ?: origTitle.ifBlank { esTitle }
                val rawReleaseDate = (enData?.get("release_date") ?: data["release_date"])
                    ?.jsonPrimitive?.content
                    ?.takeIf { it.isNotBlank() && it != "null" }
                val airDate = rawReleaseDate?.let { "${it}T00:00:00" }

                listOf(
                    EpisodeDetails(
                        episode_number = 1f,
                        name = enTitle,
                        season = 1,
                        date_upload = airDate,
                        summary = finalMovieDescription.takeIf { it.isNotBlank() },
                    ),
                )
            } else {
                emptyList()
            }

            val bgmQueries = when {
                !manualBangumiQuery.isNullOrBlank() -> listOf(manualBangumiQuery)
                isAnimation -> listOf(baseNative, origTitle, baseRomaji)
                else -> emptyList()
            }
            val bgmHit = if (bgmQueries.isNotEmpty()) searchBangumiCover(bgmQueries) else null

            val allCandidates = buildList {
                bgmHit?.second?.takeIf { it.isNotBlank() }?.let {
                    add(CoverCandidate(url = it, source = "Bangumi", lang = "ja"))
                }
                tvdbListCover?.let {
                    add(CoverCandidate(url = it, source = "TVDB", lang = "en"))
                }
                addAll(tvdbPosters)
                addAll(tmdbCoverCandidates)
                if (tmdbCoverCandidates.isEmpty() && !seriesPoster.isNullOrBlank()) {
                    add(CoverCandidate(url = seriesPoster, source = "TMDB", lang = "en"))
                }
            }.distinctBy { it.url }

            return@withContext ResolvedMetadata(
                titleRomaji = baseRomaji,
                titleEs = esTitle,
                titleNative = baseNative,
                author = baseAniAuthor.ifBlank { tmdbAuthorFallback },
                studio = baseAniStudio.ifBlank { tmdbStudios },
                description = finalMovieDescription,
                genres = genres,
                status = baseStatus,
                bangumiId = bgmHit?.first,
                bangumiCoverUrl = bgmHit?.second,
                tmdbCoverUrl = seriesPoster,
                tvdbCoverUrl = tvdbCover,
                coverCandidates = allCandidates,
                seasons = emptyList(),
                selectedSeason = 1,
                episodes = movieEpisodes,
            )
        }

        val seasonUrl = "$tmdbApiBase/tv/$tmdbId/season/$targetSeason".toHttpUrl().newBuilder()
            .addQueryParameter("api_key", cleanKey)
            .addQueryParameter("language", language)
            .build()
        val seasonData = executeGetJson(seasonUrl.toString())

        var seasonOverview = seasonData?.get("overview")?.jsonPrimitive?.content.orEmpty()
        var fallbackEpisodes = emptyList<JsonObject>()
        val rawEpArray = seasonData?.get("episodes")?.jsonArray.orEmpty()

        if (language != "es-ES" && (seasonOverview.isBlank() || rawEpArray.any {
                isGenericEpisodeTitle(it.jsonObject["name"]?.jsonPrimitive?.content)
            })
        ) {
            val esSeasonUrl = "$tmdbApiBase/tv/$tmdbId/season/$targetSeason".toHttpUrl().newBuilder()
                .addQueryParameter("api_key", cleanKey)
                .addQueryParameter("language", "es-ES")
                .build()
            val esSeasonData = executeGetJson(esSeasonUrl.toString())
            if (seasonOverview.isBlank()) {
                seasonOverview = esSeasonData?.get("overview")?.jsonPrimitive?.content.orEmpty()
            }
            fallbackEpisodes = esSeasonData?.get("episodes")?.jsonArray?.map { it.jsonObject }.orEmpty()
        }

        val needsTvdb = preferTvdbEpisodes || rawEpArray.isEmpty() || rawEpArray.any { epEl ->
            val primaryName = epEl.jsonObject["name"]?.jsonPrimitive?.content
            isGenericEpisodeTitle(primaryName)
        }
        val tvdbEpisodesMap = if (needsTvdb) {
            fetchTvdbEpisodesSpanish(
                tvdbId = tvdbId,
                queries = listOf(esTitle, origTitle, baseRomaji),
                seasonNumber = targetSeason,
            )
        } else {
            emptyMap()
        }

              val tvdbSeriesPosters = fetchTvdbPosterCandidates(
            entityType = "series",
            tvdbId = tvdbId,
            queries = listOf(origTitle, esTitle, baseRomaji),
            seasonNumber = seasonNumber,
        )

        val tvdbSeriesCover = tvdbSeriesPosters.firstOrNull { it.lang == "en" }?.url
            ?: tvdbSeriesPosters.firstOrNull()?.url

        val seasonPoster = tmdbCoverCandidates.firstOrNull { it.lang == "en" }?.url
            ?: seasonData?.get("poster_path")?.jsonPrimitive?.content
                ?.takeIf { it.isNotBlank() && it != "null" }
                ?.let { "$tmdbImgBase$it" }
            ?: seriesPoster

        val seasonName = seasonData?.get("name")?.jsonPrimitive?.content
            ?: validSeasons.firstOrNull { it.seasonNumber == targetSeason }?.name.orEmpty()

        val seasonAni = resolveSeasonAniList(baseAni, targetSeason, seasonName)
        val seasonRomaji = seasonAni?.romaji
            ?: if (targetSeason > 1) "$baseRomaji Season $targetSeason" else baseRomaji
        val seasonNative = seasonAni?.native
            ?: if (targetSeason > 1) "$baseNative 第${targetSeason}期" else baseNative
        val seasonEs = if (targetSeason > 1 && seasonName.isNotBlank() && !Regex("""(?i)^temporada\s*\d+$""").matches(seasonName.trim())) {
            "$esTitle: $seasonName"
        } else if (targetSeason > 1) {
            "$esTitle - Temporada $targetSeason"
        } else {
            esTitle
        }
        val seasonStudio = seasonAni?.studio?.takeIf { it.isNotBlank() } ?: baseAniStudio.ifBlank { tmdbStudios }
        val seasonAuthor = seasonAni?.author?.takeIf { it.isNotBlank() } ?: baseAniAuthor.ifBlank { tmdbAuthorFallback }

        val maxSeason = validSeasons.filter { it.seasonNumber > 0 }.maxOfOrNull { it.seasonNumber } ?: targetSeason
        val seasonStatus = if (targetSeason in 1 until maxSeason) SAnime.COMPLETED else baseStatus

        val bgmQueries = when {
            !manualBangumiQuery.isNullOrBlank() -> listOf(manualBangumiQuery)
            !isAnimation -> emptyList()
            targetSeason <= 1 -> listOf(seasonNative, origTitle, seasonRomaji)
            else -> listOf(
                seasonNative,
                "$baseNative 第${targetSeason}期",
                "$baseNative $targetSeason",
                seasonRomaji,
                "$baseRomaji $targetSeason",
                "$baseRomaji Season $targetSeason",
            )
        }
        val bgmHit = if (bgmQueries.isNotEmpty()) searchBangumiCover(bgmQueries) else null

        val allSeriesCandidates = buildList {
            bgmHit?.second?.takeIf { it.isNotBlank() }?.let {
                add(CoverCandidate(url = it, source = "Bangumi", lang = "ja"))
            }
            addAll(tvdbSeriesPosters)
            addAll(tmdbCoverCandidates)
            if (tmdbCoverCandidates.isEmpty() && !seasonPoster.isNullOrBlank()) {
                add(CoverCandidate(url = seasonPoster, source = "TMDB", lang = "en"))
            }
        }.distinctBy { it.url }

        val episodesList = if (rawEpArray.isNotEmpty()) {
            rawEpArray.mapIndexedNotNull { idx, epEl ->
                val epObj = epEl.jsonObject
                val epNum = epObj["episode_number"]?.jsonPrimitive?.intOrNull ?: return@mapIndexedNotNull null
                val fbObj = fallbackEpisodes.getOrNull(idx)
                val tmdbTitle = epObj["name"]?.jsonPrimitive?.content?.takeIf { !isGenericEpisodeTitle(it) }
                    ?: fbObj?.get("name")?.jsonPrimitive?.content?.takeIf { !isGenericEpisodeTitle(it) }
                val tvdbInfo = tvdbEpisodesMap[epNum]
                val tvdbTitle = tvdbInfo?.name?.takeIf { !isGenericEpisodeTitle(it) }

                val finalTitle = if (preferTvdbEpisodes) {
                    tvdbTitle ?: tmdbTitle ?: "Episodio $epNum"
                } else {
                    tmdbTitle ?: tvdbTitle ?: "Episodio $epNum"
                }

                val tmdbSummary = epObj["overview"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: fbObj?.get("overview")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                val finalSummary = tvdbInfo?.overview?.takeIf { it.isNotBlank() } ?: tmdbSummary

                val airDate = epObj["air_date"]?.jsonPrimitive?.content
                    ?.takeIf { it.isNotBlank() && it != "null" }
                    ?.let { "${it}T00:00:00" }
                    ?: tvdbInfo?.aired?.takeIf { it.isNotBlank() }?.let { "${it}T00:00:00" }

                EpisodeDetails(
                    episode_number = epNum.toFloat(),
                    name = finalTitle,
                    season = targetSeason,
                    date_upload = airDate,
                    summary = finalSummary,
                )
            }
        } else {
            tvdbEpisodesMap.entries.sortedBy { it.key }.map { (epNum, info) ->
                EpisodeDetails(
                    episode_number = epNum.toFloat(),
                    name = info.name?.takeIf { !isGenericEpisodeTitle(it) } ?: "Episodio $epNum",
                    season = targetSeason,
                    date_upload = info.aired?.takeIf { it.isNotBlank() }?.let { "${it}T00:00:00" },
                    summary = info.overview?.takeIf { it.isNotBlank() },
                )
            }
        }

        ResolvedMetadata(
            titleRomaji = seasonRomaji,
            titleEs = seasonEs,
            titleNative = seasonNative,
            author = seasonAuthor,
            studio = seasonStudio,
            description = seasonOverview.ifBlank { overview },
            genres = genres,
            status = seasonStatus,
            bangumiId = bgmHit?.first,
            bangumiCoverUrl = bgmHit?.second,
            tmdbCoverUrl = seasonPoster,
            tvdbCoverUrl = tvdbSeriesCover,
            coverCandidates = allSeriesCandidates,
            seasons = validSeasons,
            selectedSeason = targetSeason,
            episodes = episodesList,
        )
    }

    private fun cleanCollectionQuery(raw: String): String {
        return COLLECTION_WORD_REGEX.replace(raw, " ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', ':', '–', '—')
    }

    private fun normalizeTvdbImageUrl(raw: String?): String? {
        val clean = raw?.trim()?.takeIf { it.isNotBlank() && it != "null" } ?: return null
        if (clean.startsWith("http")) return clean
        val path = if (clean.startsWith("/")) clean else "/$clean"
        val host = "https://" + "artworks." + "thetvdb.com"
        return if (path.startsWith("/banners/")) "$host$path" else "$host/banners$path"
   }

      private fun buildTvdbFranchiseQueries(rawQueries: List<String>): List<String> {
        val result = LinkedHashSet<String>()
        for (raw in rawQueries) {
            val cleaned = cleanCollectionQuery(raw)
                .replace(Regex("""(?i)\b(collection|colecci[oó]n|saga|franchise|franquicia|trilogy|trilog[ií]a)\b"""), "")
                .replace(Regex("""[\s\-:]+$"""), "")
                .trim()
            if (cleaned.isNotEmpty()) {
                result.add("$cleaned Franchise")
                result.add(cleaned)
            }
        }
        return result.toList()
    }

              private fun fetchTvdbListWebPosters(listSlug: String): List<String> {
        val cleanSlug = listSlug.trim().removePrefix("/").removePrefix("lists/")
        if (cleanSlug.isEmpty()) return emptyList()

        val webUrl = okhttp3.HttpUrl.Builder()
            .scheme("https")
            .host("www." + "thetvdb.com")
            .addPathSegments("lists/$cleanSlug")
            .build()
        val req = Request.Builder()
            .url(webUrl)
            .header("User-Agent", "Mozilla/5.0")
            .build()

        val html = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body.string()
            }
        }.getOrNull() ?: return emptyList()

        val found = LinkedHashSet<String>()
        // 1. Extraer enlaces <a ... rel="artwork_posters" ... href="..."> o href antes de rel
        val anchorRegex = Regex("""<a\b[^>]*\brel=["']artwork_posters["'][^>]*>""", RegexOption.IGNORE_CASE)
        val hrefRegex = Regex("""\bhref=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        for (match in anchorRegex.findAll(html)) {
            val tag = match.value
            val rawHref = hrefRegex.find(tag)?.groupValues?.getOrNull(1)
            normalizeTvdbImageUrl(rawHref)?.let { found.add(it) }
        }

        // 2. Respaldo por si alguna URL quedó directa en /banners/v4/list/
        if (found.isEmpty()) {
            val directRegex = Regex("""https?://artworks\.thetvdb\.com/banners/v4/list/[^"'\s<>]+\.(?:jpg|jpeg|png|webp)""", RegexOption.IGNORE_CASE)
            for (m in directRegex.findAll(html)) {
                found.add(m.value)
            }
        }

        return found.toList()
    }

    private fun fetchTvdbCollectionListMetadata(queries: List<String>): TvdbListMetadata? {
        val token = getTvdbToken() ?: return null
        val expandedQueries: List<String> = buildTvdbFranchiseQueries(queries)
        val foundCovers = mutableListOf<String>()
        var overviewEs: String? = null
        val tvdbHost = "api4." + "thetvdb.com"

        for (queryStr in expandedQueries) {
            val url = okhttp3.HttpUrl.Builder()
                .scheme("https")
                .host(tvdbHost)
                .addPathSegments("v4/search")
                .addQueryParameter("query", queryStr)
                .addQueryParameter("type", "list")
                .addQueryParameter("limit", "10")
                .build()
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .build()
            val respJson = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 401) cachedTvdbToken = null
                    if (!resp.isSuccessful) null
                    else json.parseToJsonElement(resp.body.string()) as? kotlinx.serialization.json.JsonObject
                }
            }.getOrNull() ?: continue

            val hits = (respJson["data"] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { it as? kotlinx.serialization.json.JsonObject }
                ?: continue
            if (hits.isEmpty()) continue

            val sortedHits = hits.sortedWith(
                compareByDescending<kotlinx.serialization.json.JsonObject> {
                    it["isOfficial"]?.jsonPrimitive?.content == "true"
                }.thenByDescending {
                    it["name"]?.jsonPrimitive?.content?.contains("Franchise", ignoreCase = true) == true
                },
            )

            val primaryHit = sortedHits.first()
            val listId = primaryHit["tvdb_id"]?.jsonPrimitive?.content?.toIntOrNull()
                ?: primaryHit["id"]?.jsonPrimitive?.content?.substringAfterLast("-")?.toIntOrNull()

            var listSlug: String? = primaryHit["slug"]?.jsonPrimitive?.content
                ?.takeIf { it.isNotBlank() && it != "null" }

            if (listId != null) {
                val extUrl = okhttp3.HttpUrl.Builder()
                    .scheme("https")
                    .host(tvdbHost)
                    .addPathSegments("v4/lists/$listId/extended")
                    .build()
                val extReq = Request.Builder()
                    .url(extUrl)
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .build()
                val extJson = runCatching {
                    client.newCall(extReq).execute().use { resp ->
                        if (!resp.isSuccessful) null
                        else json.parseToJsonElement(resp.body.string()) as? kotlinx.serialization.json.JsonObject
                    }
                }.getOrNull()
                val extData = extJson?.get("data") as? kotlinx.serialization.json.JsonObject

                if (listSlug == null) {
                    listSlug = extData?.get("url")?.jsonPrimitive?.content
                        ?.takeIf { it.isNotBlank() && it != "null" }
                }

                // 1. Portada principal desde /extended
                normalizeTvdbImageUrl(extData?.get("image")?.jsonPrimitive?.content)?.let {
                    if (it !in foundCovers) foundCovers.add(it)
                }

                // 2. Todos los pósters adicionales de la pestaña Posters (rel="artwork_posters")
                if (listSlug != null) {
                    for (webPoster in fetchTvdbListWebPosters(listSlug)) {
                        if (webPoster !in foundCovers) foundCovers.add(webPoster)
                    }
                }

                // 3. Sinopsis en español de la lista
                val transUrl = okhttp3.HttpUrl.Builder()
                    .scheme("https")
                    .host(tvdbHost)
                    .addPathSegments("v4/lists/$listId/translations/spa")
                    .build()
                val transReq = Request.Builder()
                    .url(transUrl)
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .build()
                val transJson = runCatching {
                    client.newCall(transReq).execute().use { resp ->
                        if (!resp.isSuccessful) null
                        else json.parseToJsonElement(resp.body.string()) as? kotlinx.serialization.json.JsonObject
                    }
                }.getOrNull()
                val transData = transJson?.get("data") as? kotlinx.serialization.json.JsonObject
                overviewEs = transData?.get("overview")?.jsonPrimitive?.content
                    ?.takeIf { it.isNotBlank() && it != "null" }
            }

            if (foundCovers.isEmpty()) {
                for (hit in sortedHits) {
                    val hitCover = normalizeTvdbImageUrl(hit["image_url"]?.jsonPrimitive?.content)
                        ?: normalizeTvdbImageUrl(hit["image"]?.jsonPrimitive?.content)
                    if (hitCover != null && hitCover !in foundCovers) {
                        foundCovers.add(hitCover)
                    }
                }
            }

            if (overviewEs == null) {
                for (hit in sortedHits) {
                    val overviewsObj = hit["overviews"] as? kotlinx.serialization.json.JsonObject
                    val candidateOverview = overviewsObj?.get("spa")?.jsonPrimitive?.content
                        ?.takeIf { it.isNotBlank() && it != "null" }
                        ?: hit["overview"]?.jsonPrimitive?.content
                            ?.takeIf { it.isNotBlank() && it != "null" }
                    if (candidateOverview != null) {
                        overviewEs = candidateOverview
                        break
                    }
                }
            }

            if (foundCovers.isNotEmpty() || overviewEs != null) {
                return TvdbListMetadata(
                    coverUrl = foundCovers.firstOrNull(),
                    coverUrls = foundCovers,
                    overviewEs = overviewEs,
                )
            }
        }
        return null
    }


     private fun fetchTvdbPosterCandidates(
        entityType: String, // "movies" o "series"
        tvdbId: Int?,
        queries: List<String>,
        seasonNumber: Int? = null,
        year: String? = null,
    ): List<CoverCandidate> {
        val token = getTvdbToken() ?: return emptyList()
        val resolvedId = tvdbId ?: if (entityType == "movies") {
            searchTvdbMovieId(token, queries, year)
        } else {
            searchTvdbSeriesId(token, queries)
        } ?: return emptyList()

        val extendedUrl = "https://api4.thetvdb.com".toHttpUrl().newBuilder()
            .addPathSegments("v4/$entityType/$resolvedId/extended")
            .build()

        val req = Request.Builder()
            .url(extendedUrl)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .build()
        val respJson = runCatching {
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401) cachedTvdbToken = null
                if (!resp.isSuccessful) null else json.parseToJsonElement(resp.body.string()).jsonObject
            }
        }.getOrNull() ?: return emptyList()

        val dataObj = respJson["data"]?.jsonObject ?: return emptyList()
        val artworks = dataObj["artworks"]?.jsonArray

        // Buscar IDs e imagen directa de la temporada si se solicitó una temporada específica
        var targetSeasonIds = emptySet<Int>()
        var directSeasonCoverUrl: String? = null
        if (entityType == "series" && seasonNumber != null && seasonNumber > 0) {
            val seasonsArray = dataObj["seasons"]?.jsonArray.orEmpty()
            val matchingSeasons = seasonsArray.mapNotNull { el ->
                val sObj = el.jsonObject
                val num = sObj["number"]?.jsonPrimitive?.intOrNull
                if (num == seasonNumber) sObj else null
            }
            // Priorizar temporadas oficiales ("official") sobre DVD/Absolute
            val officialSeasons = matchingSeasons.filter { sObj ->
                sObj["type"]?.jsonObject?.get("type")?.jsonPrimitive?.content == "official"
            }.ifEmpty { matchingSeasons }

            targetSeasonIds = officialSeasons.mapNotNull { it["id"]?.jsonPrimitive?.intOrNull }.toSet()
            directSeasonCoverUrl = officialSeasons.firstNotNullOfOrNull { sObj ->
                normalizeTvdbImageUrl(sObj["image"]?.jsonPrimitive?.content)
            }
        }

        fun parseArtworks(filterBlock: (kotlinx.serialization.json.JsonObject) -> Boolean): List<CoverCandidate> {
            return artworks?.mapNotNull { el ->
                val obj = el.jsonObject
                if (!filterBlock(obj)) return@mapNotNull null

                val rawImg = obj["image"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
                    ?: return@mapNotNull null
                val fullUrl = normalizeTvdbImageUrl(rawImg) ?: return@mapNotNull null

                val rawLang = obj["language"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
                val lang = when (rawLang?.lowercase()) {
                    "eng" -> "en"
                    "spa" -> "es"
                    "jpn" -> "ja"
                    null -> "neutral"
                    else -> rawLang.lowercase()
                }
                CoverCandidate(
                    url = fullUrl,
                    source = "TVDB",
                    lang = lang,
                )
            }.orEmpty()
        }

        val candidates = mutableListOf<CoverCandidate>()

        if (entityType == "series" && seasonNumber != null && seasonNumber > 0) {
            // 1. Pósters de temporada (type == 7) vinculados al seasonId
            if (targetSeasonIds.isNotEmpty()) {
                candidates.addAll(
                    parseArtworks { obj ->
                        val type = obj["type"]?.jsonPrimitive?.intOrNull
                        val sId = obj["seasonId"]?.jsonPrimitive?.intOrNull
                        type == 7 && sId != null && sId in targetSeasonIds
                    },
                )
            }
            // 2. Imagen principal de la temporada en data.seasons si no vino duplicada
            if (directSeasonCoverUrl != null && candidates.none { it.url == directSeasonCoverUrl }) {
                candidates.add(
                    0,
                    CoverCandidate(
                        url = directSeasonCoverUrl,
                        source = "TVDB",
                        lang = "en",
                    ),
                )
            }
        }

        // 3. Si es película, colección (seasonNumber == null), o esa temporada no tuvo pósters propios, usar los generales
        if (candidates.isEmpty()) {
            val posterType = if (entityType == "movies") 14 else 2
            candidates.addAll(
                parseArtworks { obj ->
                    val type = obj["type"]?.jsonPrimitive?.intOrNull
                    type == null || type == posterType
                },
            )
        }

        return candidates
            .distinctBy { it.url }
            .sortedBy {
                when (it.lang) {
                    "en" -> 0
                    "neutral" -> 1
                    "es" -> 2
                    else -> 3
                }
            }
    }

       private fun fetchTvdbMovieOverviewSpanish(tvdbId: Int?, queries: List<String>, year: String? = null): String? {
        val token = getTvdbToken() ?: return null
        val resolvedMovieId = tvdbId ?: searchTvdbMovieId(token, queries, year) ?: return null

        val transUrl = okhttp3.HttpUrl.Builder()
            .scheme("https")
            .host("api4." + "thetvdb.com")
            .addPathSegments("v4/movies/$resolvedMovieId/translations/spa")
            .build()
        val req = Request.Builder()
            .url(transUrl)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .build()
        val respJson = runCatching {
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401) cachedTvdbToken = null
                if (!resp.isSuccessful) null else json.parseToJsonElement(resp.body.string()).jsonObject
            }
        }.getOrNull() ?: return null

        return respJson["data"]?.jsonObject
            ?.get("overview")?.jsonPrimitive?.content
            ?.takeIf { it.isNotBlank() && it != "null" }
    }

    private fun searchTvdbMovieId(token: String, queries: List<String>, year: String? = null): Int? {
        val seen = mutableSetOf<String>()
        for (raw in queries) {
            val q = cleanCollectionQuery(raw)
            if (q.isEmpty() || !seen.add(q.lowercase())) continue
            val urlBuilder = okhttp3.HttpUrl.Builder()
                .scheme("https")
                .host("api4." + "thetvdb.com")
                .addPathSegments("v4/search")
                .addQueryParameter("query", q)
                .addQueryParameter("type", "movie")
                .addQueryParameter("limit", "10")
            if (!year.isNullOrBlank()) {
                urlBuilder.addQueryParameter("year", year)
            }
            val req = Request.Builder()
                .url(urlBuilder.build())
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .build()
            val respJson = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else json.parseToJsonElement(resp.body.string()).jsonObject
                }
            }.getOrNull() ?: continue

            val hits = respJson["data"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
            if (hits.isEmpty()) continue

            fun matchesExactTitle(hit: JsonObject): Boolean {
                val target = q.lowercase()
                val mainName = hit["name"]?.jsonPrimitive?.content?.trim()?.lowercase()
                if (mainName == target) return true
                val translations = hit["translations"] as? JsonObject
                return translations?.values?.any {
                    it.jsonPrimitive.content.trim().lowercase() == target
                } == true
            }

            val bestHit = (if (!year.isNullOrBlank()) {
                hits.firstOrNull { it["year"]?.jsonPrimitive?.content == year && matchesExactTitle(it) }
                    ?: hits.firstOrNull { it["year"]?.jsonPrimitive?.content == year }
            } else {
                null
            }) ?: hits.firstOrNull { matchesExactTitle(it) }
                ?: hits.firstOrNull()
                ?: continue

            val movieId = bestHit["tvdb_id"]?.jsonPrimitive?.content?.toIntOrNull()
                ?: bestHit["id"]?.jsonPrimitive?.content?.substringAfterLast("-")?.toIntOrNull()
            if (movieId != null) return movieId
        }
        return null
    }

    private fun isGenericEpisodeTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return true
        val trimmed = title.trim()
        return Regex("""(?i)^(episodio|episode|cap[ií]tulo|ep\.?)\s*\d+$""").matches(trimmed) ||
            trimmed.equals("TBA", ignoreCase = true) ||
            trimmed.equals("To Be Announced", ignoreCase = true)
    }

    private fun getTvdbToken(): String? {
        cachedTvdbToken?.let { return it }
        val payload = buildJsonObject {
            put("apikey", TVDB_PUBLIC_KEY)
        }.toString()
        val loginUrl = okhttp3.HttpUrl.Builder()
            .scheme("https")
            .host("api4." + "thetvdb.com")
            .addPathSegments("v4/login")
            .build()
        val req = Request.Builder()
            .url(loginUrl)
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "application/json")
            .build()
        val respJson = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else json.parseToJsonElement(resp.body.string()).jsonObject
            }
        }.getOrNull() ?: return null
        val token = respJson["data"]?.jsonObject?.get("token")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        if (token != null) {
            cachedTvdbToken = token
        }
        return token
    }


    private fun fetchTvdbEpisodesSpanish(
        tvdbId: Int?,
        queries: List<String>,
        seasonNumber: Int,
    ): Map<Int, TvdbEpisodeInfo> {
        val token = getTvdbToken() ?: return emptyMap()
        val resolvedSeriesId = tvdbId ?: searchTvdbSeriesId(token, queries) ?: return emptyMap()

        val url = "https://api4.thetvdb.com/v4/series/$resolvedSeriesId/episodes/official/spa".toHttpUrl().newBuilder()
            .addQueryParameter("page", "0")
            .addQueryParameter("season", seasonNumber.toString())
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .build()
        val respJson = runCatching {
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401) {
                    cachedTvdbToken = null
                }
                if (!resp.isSuccessful) null else json.parseToJsonElement(resp.body.string()).jsonObject
            }
        }.getOrNull() ?: return emptyMap()

        val episodesArray = respJson["data"]?.jsonObject?.get("episodes")?.jsonArray
            ?: respJson["data"]?.jsonArray
            ?: return emptyMap()

        val result = mutableMapOf<Int, TvdbEpisodeInfo>()
        for (el in episodesArray) {
            val obj = el.jsonObject
            val sNum = obj["seasonNumber"]?.jsonPrimitive?.intOrNull ?: seasonNumber
            if (sNum != seasonNumber) continue
            val epNum = obj["number"]?.jsonPrimitive?.intOrNull ?: continue
            val name = obj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
            val overview = obj["overview"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
            val aired = obj["aired"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
            if (name != null || overview != null) {
                result[epNum] = TvdbEpisodeInfo(name = name, overview = overview, aired = aired)
            }
        }
        return result
    }

    private fun searchTvdbSeriesId(token: String, queries: List<String>): Int? {
        val seen = mutableSetOf<String>()
        for (raw in queries) {
            val q = raw.trim()
            if (q.isEmpty() || !seen.add(q)) continue
            val url = "https://api4.thetvdb.com/v4/search".toHttpUrl().newBuilder()
                .addQueryParameter("query", q)
                .addQueryParameter("type", "series")
                .addQueryParameter("limit", "5")
                .build()
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .build()
            val respJson = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else json.parseToJsonElement(resp.body.string()).jsonObject
                }
            }.getOrNull() ?: continue

            val firstHit = respJson["data"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
            val tvdbId = firstHit["tvdb_id"]?.jsonPrimitive?.content?.toIntOrNull()
                ?: firstHit["id"]?.jsonPrimitive?.content?.substringAfterLast("-")?.toIntOrNull()
            if (tvdbId != null) return tvdbId
        }
        return null
    }

    suspend fun saveDetailsJson(
        anime: Anime,
        title: String?,
        author: String?,
        artist: String?,
        description: String?,
        genres: List<String>?,
        status: Int?,
        season: Int? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val animeDir = resolveAnimeDir(anime)
                ?: throw IllegalStateException("No se encontró la carpeta local del anime: ${anime.url}")

            val detailsObj = buildJsonObject {
                title?.takeIf { it.isNotBlank() }?.let { put("title", it) }
                author?.takeIf { it.isNotBlank() }?.let { put("author", it) }
                artist?.takeIf { it.isNotBlank() }?.let { put("artist", it) }
                description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
                if (!genres.isNullOrEmpty()) {
                    putJsonArray("genre") {
                        genres.filter { it.isNotBlank() }.forEach { add(JsonPrimitive(it)) }
                    }
                }
                status?.let { put("status", it) }
                season?.takeIf { it > 0 }?.let { put("season", it) }
            }

            val jsonText = json.encodeToString(detailsObj)
            writeBytesToUniFile(animeDir, "details.json", jsonText.toByteArray(Charsets.UTF_8))
            "details.json guardado en ${animeDir.name ?: anime.url}"
        }
    }

    suspend fun saveFilesToAnimeDir(
        anime: Anime,
        episodes: List<EpisodeDetails>,
        coverUrl: String?,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val animeDir = resolveAnimeDir(anime)
                ?: throw IllegalStateException("No se encontró la carpeta local del anime: ${anime.url}")

            if (episodes.isNotEmpty()) {
                val jsonText = json.encodeToString(episodes)
                writeBytesToUniFile(animeDir, "episodes.json", jsonText.toByteArray(Charsets.UTF_8))
            }

            if (!coverUrl.isNullOrBlank()) {
                val coverBytes = downloadAndResizeCoverTo680x1000(coverUrl)
                if (coverBytes != null) {
                    writeBytesToUniFile(animeDir, "cover.data", coverBytes)
                }
            }

            "Guardado en ${animeDir.name ?: anime.url}"
        }
    }

    suspend fun saveEpisodesOnly(
        anime: Anime,
        episodes: List<EpisodeDetails>,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val animeDir = resolveAnimeDir(anime)
                ?: throw IllegalStateException("No se encontró la carpeta local del anime: ${anime.url}")
            if (episodes.isEmpty()) {
                throw IllegalStateException("No hay episodios disponibles para guardar")
            }
            val jsonText = json.encodeToString(episodes)
            writeBytesToUniFile(animeDir, "episodes.json", jsonText.toByteArray(Charsets.UTF_8))
            "episodes.json guardado (${episodes.size} ep.)"
        }
    }

    private fun writeBytesToUniFile(dir: UniFile, filename: String, bytes: ByteArray) {
        dir.findFile(filename)?.delete()
        val target = dir.createFile(filename)
            ?: throw IllegalStateException("No se pudo crear $filename en ${dir.name}")
        target.openOutputStream().use { out ->
            out.write(bytes)
            out.flush()
        }
    }

    private fun downloadAndResizeCoverTo680x1000(imageUrl: String): ByteArray? {
        val req = Request.Builder()
            .url(imageUrl)
            .header("User-Agent", "AniZen/1.0")
            .build()
        val rawBytes = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body.bytes()
        }
        val srcBitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null

        val targetW = 680
        val targetH = 1000
        val outBitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBitmap)

        val scale = max(targetW.toFloat() / srcBitmap.width, targetH.toFloat() / srcBitmap.height)
        val drawW = srcBitmap.width * scale
        val drawH = srcBitmap.height * scale
        val offsetX = (targetW - drawW) / 2f
        val offsetY = (targetH - drawH) / 2f

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(srcBitmap, null, RectF(offsetX, offsetY, offsetX + drawW, offsetY + drawH), paint)
        srcBitmap.recycle()

        val baos = ByteArrayOutputStream()
        outBitmap.compress(Bitmap.CompressFormat.JPEG, 92, baos)
        outBitmap.recycle()
        return baos.toByteArray()
    }

    private data class AniListNode(
        val romaji: String?,
        val native: String?,
        val author: String?,
        val studio: String?,
        val sequelRomaji: String?,
    )

    private fun fetchAniListMedia(queries: List<String>): AniListNode? {
        val gql = """
query (${'$'}search: String) {
  Media(search: ${'$'}search, type: ANIME) {
                title { romaji native }
                studios(isMain: true) { nodes { name } }
                staff(sort: [RELEVANCE, ID], perPage: 15) {
                  edges {
                    role
                    node { name { full } }
                  }
                }
                relations {
                  edges {
                    relationType
                    node {
                      type
                      format
                      title { romaji }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        for (q in queries) {
            val clean = q.trim()
            if (clean.isEmpty()) continue
            val payload = buildJsonObject {
                put("query", gql)
                putJsonObject("variables") { put("search", clean) }
            }.toString()

            val req = Request.Builder()
                .url("https://graphql.anilist.co")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Accept", "application/json")
                .build()

            val respJson = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else json.parseToJsonElement(resp.body.string()).jsonObject
                }
            }.getOrNull() ?: continue

            val media = respJson["data"]?.jsonObject?.get("Media")?.jsonObject ?: continue
            val titleObj = media["title"]?.jsonObject
            val romaji = titleObj?.get("romaji")?.jsonPrimitive?.content
            val native = titleObj?.get("native")?.jsonPrimitive?.content
            val studio = media["studios"]?.jsonObject?.get("nodes")?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("name")?.jsonPrimitive?.content

            val sequel = media["relations"]?.jsonObject?.get("edges")?.jsonArray
                ?.firstOrNull { edgeEl ->
                    val e = edgeEl.jsonObject
                    val rel = e["relationType"]?.jsonPrimitive?.content
                    val node = e["node"]?.jsonObject
                    val type = node?.get("type")?.jsonPrimitive?.content
                    val format = node?.get("format")?.jsonPrimitive?.content
                    rel == "SEQUEL" && type == "ANIME" && (format == "TV" || format == "ONA")
                }?.jsonObject?.get("node")?.jsonObject?.get("title")?.jsonObject?.get("romaji")?.jsonPrimitive?.content
            val author = media["staff"]?.jsonObject?.get("edges")?.jsonArray
                ?.mapNotNull { edgeEl ->
                    val edge = edgeEl.jsonObject
                    val role = edge["role"]?.jsonPrimitive?.content.orEmpty()
                    if (
                        role.contains("Original Creator", ignoreCase = true) ||
                        role.contains("Original Story", ignoreCase = true)
                    ) {
                        edge["node"]?.jsonObject?.get("name")?.jsonObject?.get("full")?.jsonPrimitive?.content
                    } else {
                        null
                    }
                }
                ?.distinct()
                ?.joinToString(", ")
                ?.takeIf { it.isNotBlank() }

            return AniListNode(romaji, native, author, studio, sequel)
        }
        return null
    }

    private fun resolveSeasonAniList(base: AniListNode?, seasonNumber: Int, seasonName: String): AniListNode? {
        if (base == null || seasonNumber <= 1) return base
        var current: AniListNode = base
        for (step in 2..seasonNumber) {
            val nextTitle = current.sequelRomaji ?: break
            val nextNode = fetchAniListMedia(listOf(nextTitle)) ?: break
            current = nextNode
        }
        if (current != base) return current

        val r = base.romaji.orEmpty()
        val n = base.native.orEmpty()
        return fetchAniListMedia(listOf("$r $seasonNumber", "$r Season $seasonNumber", "$n $seasonNumber", seasonName)) ?: base
    }

    private fun searchBangumiCover(queries: List<String>): Pair<Int, String>? {
        val seen = mutableSetOf<String>()
        for (raw in queries) {
            val q = raw.trim()
            if (q.isEmpty() || !seen.add(q)) continue

            if (q.all { it.isDigit() }) {
                val subj = executeGetJson("https://api.bgm.tv/v0/subjects/$q") ?: continue
                val id = subj["id"]?.jsonPrimitive?.intOrNull ?: continue
                val images = subj["images"]?.jsonObject
                val img = images?.get("large")?.jsonPrimitive?.content
                    ?.takeIf { it.isNotBlank() }
                    ?: images?.get("common")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                if (img != null) return id to img
            } else {
                val body = buildJsonObject {
                    put("keyword", q)
                    putJsonObject("filter") {
                        putJsonArray("type") { add(JsonPrimitive(2)) }
                    }
                }.toString()

                val req = Request.Builder()
                    .url("https://api.bgm.tv/v0/search/subjects?limit=6")
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .header("User-Agent", "AniZen/1.0 (https://github.com/haeran22/AniZen)")
                    .build()

                val root = runCatching {
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) null else json.parseToJsonElement(resp.body.string()).jsonObject
                    }
                }.getOrNull() ?: continue

                val hit = root["data"]?.jsonArray?.firstOrNull { itemEl ->
                    val imgs = itemEl.jsonObject["images"]?.jsonObject
                    !imgs?.get("large")?.jsonPrimitive?.content.isNullOrBlank() ||
                        !imgs?.get("common")?.jsonPrimitive?.content.isNullOrBlank()
                }?.jsonObject ?: continue

                val id = hit["id"]?.jsonPrimitive?.intOrNull ?: continue
                val imgs = hit["images"]?.jsonObject
                val img = imgs?.get("large")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: imgs?.get("common")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                if (img != null) return id to img
            }
        }
        return null
    }

       private fun executeGetJson(url: String): JsonObject? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .header("Accept", "application/json")
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) json.parseToJsonElement(resp.body.string()).jsonObject else null
            }
        }.getOrNull() ?: runCatching {
            Injekt.get<NetworkHelper>().client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) json.parseToJsonElement(resp.body.string()).jsonObject else null
            }
        }.getOrNull()
    }


    private fun mapStatusToAniZen(status: String?, isMovie: Boolean): Int {
        if (isMovie) return SAnime.COMPLETED
        return when (status?.lowercase()) {
            "returning series", "in production", "planned" -> SAnime.ONGOING
            "ended" -> SAnime.COMPLETED
            "canceled" -> SAnime.CANCELLED
            else -> SAnime.UNKNOWN
        }
    }
}
