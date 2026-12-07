package eu.kanade.tachiyomi.ui.anime

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import tachiyomi.domain.anime.model.Anime

private val CLEAN_FOLDER_REGEX = Regex("(?i)\\[.*?\\]|\\(.*?\\)|(?:s|season|temporada)\\s*\\d+")
private val DETECT_SEASON_REGEX = Regex("(?i)(?:^|\\b|\\s|\\[|_)(?:s|season\\s*|temporada\\s*)(\\d+)(?:\\s|e|x|\\||-|\\.|\\b|\\]|_|$)")
private fun clearMetadataSearchTempCache(context: android.content.Context) {
    runCatching {
        coil3.SingletonImageLoader.get(context).memoryCache?.clear()
        listOfNotNull(context.cacheDir, context.externalCacheDir).forEach { dir ->
            dir.listFiles()?.forEach { child ->
                if (child.name.contains("http", ignoreCase = true) ||
                    child.name.contains("okhttp", ignoreCase = true) ||
                    child.name.contains("json", ignoreCase = true)
                ) {
                    child.deleteRecursively()
                }
            }
        }
    }
}

@Composable
private fun rememberNoDiskCacheImageRequest(url: String?): coil3.request.ImageRequest {
    val context = LocalContext.current
    return remember(url) {
        coil3.request.ImageRequest.Builder(context)
            .data(url)
            .diskCachePolicy(coil3.request.CachePolicy.DISABLED)
            .build()
    }
}
@Composable
fun LocalMetadataSearchDialog(
    anime: Anime,
    onDismissRequest: () -> Unit,
    onApplyMetadata: (
        title: String,
        author: String,
        artist: String,
        description: String,
        genres: List<String>,
        status: Int,
        coverSaved: Boolean,
        season: Int,
    ) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val isPelisSource = anime.source == tachiyomi.source.localanime.LocalAnimeSource.PELIS_ID

    val detectedSeason = remember(anime.url) {
        val folderPart = if (anime.url.contains('/')) anime.url.substringAfterLast('/') else anime.url
        DETECT_SEASON_REGEX.find(folderPart)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    val initialQuery = remember(anime.url, anime.title, isPelisSource) {
        val rawName = if (anime.url.contains('/')) {
            if (isPelisSource) {
                anime.url.substringAfterLast('/')
            } else {
                anime.url.substringBefore('/')
            }
        } else {
            anime.title.ifBlank { anime.url }
        }
        rawName.replace(CLEAN_FOLDER_REGEX, " ").replace(Regex("\\s+"), " ").trim()
    }

    var searchQuery by remember { mutableStateOf(initialQuery) }
    var mediaType by remember { mutableStateOf(if (isPelisSource) "movie" else "tv") }
    var language by remember { mutableStateOf("es-MX") }
    var titleFormat by remember { mutableStateOf("romaji") }

    var coverSourceFilter by remember { mutableStateOf("ALL") } // "ALL", "TMDB", "TVDB", "Bangumi"
    var coverLangFilter by remember { mutableStateOf("en") } // "en", "es", "ALL"
    var selectedCoverUrl by remember { mutableStateOf<String?>(null) }

    var isSearching by remember { mutableStateOf(false) }
    var isLoadingDetails by remember { mutableStateOf(false) }
    var isSaving by remember { mutableStateOf(false) }

    var searchResults by remember { mutableStateOf<List<LocalMetadataFetcher.TmdbSearchItem>>(emptyList()) }
    var selectedItem by remember { mutableStateOf<LocalMetadataFetcher.TmdbSearchItem?>(null) }
    var resolvedMetadata by remember { mutableStateOf<LocalMetadataFetcher.ResolvedMetadata?>(null) }
    var selectedSeason by remember { mutableIntStateOf(if (isPelisSource) 1000 else (detectedSeason ?: 1)) }
    var manualBgmQuery by remember { mutableStateOf("") }

    fun resolveDefaultCover(meta: LocalMetadataFetcher.ResolvedMetadata, isCol: Boolean): String? {
        val list = meta.coverCandidates
        if (list.isNotEmpty()) {
            if (isCol) {
                list.firstOrNull { it.source == "TVDB" && it.lang == "en" }?.let { return it.url }
                list.firstOrNull { it.source == "TVDB" }?.let { return it.url }
            }
            list.firstOrNull { it.lang == "en" }?.let { return it.url }
            list.firstOrNull { it.lang == "neutral" }?.let { return it.url }
            return list.first().url
        }
        return meta.tvdbCoverUrl?.takeIf { it.isNotBlank() && isCol }
            ?: meta.tmdbCoverUrl?.takeIf { it.isNotBlank() }
            ?: meta.tvdbCoverUrl?.takeIf { it.isNotBlank() }
            ?: meta.bangumiCoverUrl
    }

    fun runSearch() {
        val q = searchQuery.trim()
        if (q.isEmpty()) return
        scope.launch {
            isSearching = true
            selectedItem = null
            resolvedMetadata = null
            selectedCoverUrl = null
            val baseResults = LocalMetadataFetcher.searchTmdb(q, mediaType, language)
            val isCollectionQuery = Regex("""(?i)\b(collection|colecci[oó]n|trilogy|trilog[ií]a|saga|franchise|franquicia)\b""").containsMatchIn(q)
            searchResults = if (mediaType == "movie" && isCollectionQuery) {
                val cleanQ = Regex("""(?i)\b(collection|colecci[oó]n|trilogy|trilog[ií]a|saga|franchise|franquicia)\b""").replace(q, " ")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                val colResults = LocalMetadataFetcher.searchTmdb(cleanQ.ifEmpty { q }, "collection", language)
                (colResults + baseResults).distinctBy { "${it.mediaType}_${it.id}" }
            } else {
                baseResults
            }
            isSearching = false
        }
    }

    fun loadDetailsFor(item: LocalMetadataFetcher.TmdbSearchItem, season: Int?, bgmOverride: String? = null) {
        scope.launch {
            isLoadingDetails = true
            selectedItem = item
            val meta = LocalMetadataFetcher.fetchFullMetadata(
                tmdbId = item.id,
                mediaType = item.mediaType,
                language = language,
                seasonNumber = season,
                manualBangumiQuery = bgmOverride,
            )
            resolvedMetadata = meta
            if (meta != null) {
                selectedSeason = if (item.mediaType == "movie") 1000 else meta.selectedSeason
                if (bgmOverride == null) {
                    manualBgmQuery = meta.titleNative.ifBlank { meta.titleRomaji }
                }
                val isCol = item.mediaType == "collection"
                coverSourceFilter = if (isCol && meta.coverCandidates.any { it.source == "TVDB" }) "TVDB" else "ALL"
                coverLangFilter = if (meta.coverCandidates.any { it.lang == "en" }) "en" else "ALL"
                selectedCoverUrl = resolveDefaultCover(meta, isCol)
            }
            isLoadingDetails = false
        }
    }

    LaunchedEffect(Unit) {
        if (searchQuery.isNotBlank()) {
            runSearch()
        }
    }

   AlertDialog(
        onDismissRequest = {
            if (!isSaving) {
                clearMetadataSearchTempCache(context)
                onDismissRequest()
            }
        },
        title = {
            Text(
                text = "Autocompletar (TMDB + TVDB + Bangumi)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 540.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Buscar título") },
                    )
                    Button(
                        onClick = { runSearch() },
                        enabled = !isSearching && !isLoadingDetails && !isSaving,
                    ) {
                        Text("Buscar")
                    }
                }

                // Fila única de desplegables: Tipo | Idioma Metadatos | Formato de Título
                var typeMenuExpanded by remember { mutableStateOf(false) }
                var langMenuExpanded by remember { mutableStateOf(false) }
                var titleMenuExpanded by remember { mutableStateOf(false) }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 1. Tipo (Serie / Película)
                    Box(modifier = Modifier.weight(1f)) {
                        OutlinedButton(
                            onClick = { typeMenuExpanded = true },
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text(
                                text = if (mediaType == "movie") "Película ▼" else "Serie ▼",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        androidx.compose.material3.DropdownMenu(
                            expanded = typeMenuExpanded,
                            onDismissRequest = { typeMenuExpanded = false },
                        ) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("Serie (TV)") },
                                onClick = {
                                    typeMenuExpanded = false
                                    mediaType = "tv"
                                    if (selectedSeason == 1000) selectedSeason = detectedSeason ?: 1
                                    runSearch()
                                },
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("Película") },
                                onClick = {
                                    typeMenuExpanded = false
                                    mediaType = "movie"
                                    selectedSeason = 1000
                                    runSearch()
                                },
                            )
                        }
                    }

                    // 2. Idioma Metadatos (es-MX / es-ES)
                    Box(modifier = Modifier.weight(1f)) {
                        OutlinedButton(
                            onClick = { langMenuExpanded = true },
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text(
                                text = "$language ▼",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        androidx.compose.material3.DropdownMenu(
                            expanded = langMenuExpanded,
                            onDismissRequest = { langMenuExpanded = false },
                        ) {
                            listOf("es-MX" to "es-MX", "es-ES" to "es-ES").forEach { (code, label) ->
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        langMenuExpanded = false
                                        language = code
                                        selectedItem?.let { loadDetailsFor(it, selectedSeason) }
                                    },
                                )
                            }
                        }
                    }

                    // 3. Formato de título (Romaji / Español / Nativo)
                    Box(modifier = Modifier.weight(1f)) {
                        val titleLabel = when (titleFormat) {
                            "es" -> "Español"
                            "native" -> "Nativo"
                            else -> "Romaji"
                        }
                        OutlinedButton(
                            onClick = { titleMenuExpanded = true },
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text(
                                text = "$titleLabel ▼",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        androidx.compose.material3.DropdownMenu(
                            expanded = titleMenuExpanded,
                            onDismissRequest = { titleMenuExpanded = false },
                        ) {
                            listOf(
                                "romaji" to "Romaji",
                                "es" to "Español",
                                "native" to "Nativo",
                            ).forEach { (key, label) ->
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        titleMenuExpanded = false
                                        titleFormat = key
                                    },
                                )
                            }
                        }
                    }
                }

                if (isSearching || isLoadingDetails) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (resolvedMetadata != null) {
                    val meta = resolvedMetadata!!
                    val chosenTitle = when (titleFormat) {
                        "native" -> meta.titleNative.ifBlank { meta.titleRomaji.ifBlank { meta.titleEs } }
                        "es" -> meta.titleEs.ifBlank { meta.titleRomaji.ifBlank { meta.titleNative } }
                        else -> meta.titleRomaji.ifBlank { meta.titleEs.ifBlank { meta.titleNative } }
                    }

                    val allCandidates = remember(meta) {
                        meta.coverCandidates.ifEmpty {
                            buildList {
                                meta.tvdbCoverUrl?.takeIf { it.isNotBlank() }?.let {
                                    add(LocalMetadataFetcher.CoverCandidate(it, "TVDB", "en"))
                                }
                                meta.tmdbCoverUrl?.takeIf { it.isNotBlank() }?.let {
                                    add(LocalMetadataFetcher.CoverCandidate(it, "TMDB", "en"))
                                }
                                meta.bangumiCoverUrl?.takeIf { it.isNotBlank() }?.let {
                                    add(LocalMetadataFetcher.CoverCandidate(it, "Bangumi", "ja"))
                                }
                            }
                        }
                    }

                    val filteredCandidates = remember(allCandidates, coverSourceFilter, coverLangFilter) {
                        allCandidates.filter { cand ->
                            val matchSource = coverSourceFilter == "ALL" || cand.source.equals(coverSourceFilter, ignoreCase = true)
                            val matchLang = coverLangFilter == "ALL" || cand.lang.equals(coverLangFilter, ignoreCase = true)
                            matchSource && matchLang
                        }
                    }

                    val activeCoverUrl = selectedCoverUrl
                        ?: filteredCandidates.firstOrNull()?.url
                        ?: allCandidates.firstOrNull()?.url

                    OutlinedButton(
                        onClick = {
                            resolvedMetadata = null
                            selectedItem = null
                            selectedCoverUrl = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("← Volver a resultados")
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        AsyncImage(
                            model = rememberNoDiskCacheImageRequest(activeCoverUrl),
                            contentDescription = chosenTitle,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .width(84.dp)
                                .height(124.dp)
                                .clip(RoundedCornerShape(8.dp)),
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = chosenTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (meta.author.isNotBlank()) {
                                Text(
                                    text = "Autor: ${meta.author}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (meta.studio.isNotBlank()) {
                                Text(
                                    text = "Estudio: ${meta.studio}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (meta.bangumiId != null) {
                                Text(
                                    text = "Bangumi ID: #${meta.bangumiId}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text(
                                text = "Episodios listos: ${meta.episodes.size} (sin descripción)",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }

                    // Filtros de galería de carátulas: Fuente + Idioma de carátula
                    var sourceMenuExpanded by remember { mutableStateOf(false) }
                    var coverLangMenuExpanded by remember { mutableStateOf(false) }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Filtro Fuente: Todas / TMDB / TVDB / Bangumi
                        Box(modifier = Modifier.weight(1f)) {
                            OutlinedButton(
                                onClick = { sourceMenuExpanded = true },
                                modifier = Modifier.fillMaxWidth(),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                val srcLabel = if (coverSourceFilter == "ALL") "Fuente: Todas" else "Fuente: $coverSourceFilter"
                                Text(
                                    text = "$srcLabel ▼",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            androidx.compose.material3.DropdownMenu(
                                expanded = sourceMenuExpanded,
                                onDismissRequest = { sourceMenuExpanded = false },
                            ) {
                                listOf(
                                    "ALL" to "Todas las fuentes",
                                    "TMDB" to "TMDB",
                                    "TVDB" to "TVDB",
                                    "Bangumi" to "Bangumi",
                                ).forEach { (key, label) ->
                                    androidx.compose.material3.DropdownMenuItem(
                                        text = { Text(label) },
                                        onClick = {
                                            sourceMenuExpanded = false
                                            coverSourceFilter = key
                                            val nextList = allCandidates.filter { c ->
                                                (key == "ALL" || c.source.equals(key, true)) &&
                                                    (coverLangFilter == "ALL" || c.lang.equals(coverLangFilter, true))
                                            }
                                            if (nextList.isNotEmpty() && nextList.none { it.url == selectedCoverUrl }) {
                                                selectedCoverUrl = nextList.first().url
                                            }
                                        },
                                    )
                                }
                            }
                        }

                        // Filtro Idioma Carátula: EN / ES / Todas
                        Box(modifier = Modifier.weight(1f)) {
                            OutlinedButton(
                                onClick = { coverLangMenuExpanded = true },
                                modifier = Modifier.fillMaxWidth(),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                val langLabel = when (coverLangFilter) {
                                    "en" -> "Cover: EN"
                                    "es" -> "Cover: ES"
                                    else -> "Cover: Todas"
                                }
                                Text(
                                    text = "$langLabel ▼",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            androidx.compose.material3.DropdownMenu(
                                expanded = coverLangMenuExpanded,
                                onDismissRequest = { coverLangMenuExpanded = false },
                            ) {
                                listOf(
                                    "en" to "Inglés (EN)",
                                    "es" to "Español (ES)",
                                    "ALL" to "Todos los idiomas",
                                ).forEach { (key, label) ->
                                    androidx.compose.material3.DropdownMenuItem(
                                        text = { Text(label) },
                                        onClick = {
                                            coverLangMenuExpanded = false
                                            coverLangFilter = key
                                            val nextList = allCandidates.filter { c ->
                                                (coverSourceFilter == "ALL" || c.source.equals(coverSourceFilter, true)) &&
                                                    (key == "ALL" || c.lang.equals(key, true))
                                            }
                                            if (nextList.isNotEmpty() && nextList.none { it.url == selectedCoverUrl }) {
                                                selectedCoverUrl = nextList.first().url
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }

                    // Galería horizontal de carátulas disponibles
                    if (filteredCandidates.isNotEmpty()) {
                        LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(filteredCandidates) { cand ->
                                val isSelected = cand.url == activeCoverUrl
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier
                                        .width(66.dp)
                                        .clickable { selectedCoverUrl = cand.url },
                                ) {
                                                                      AsyncImage(
                                        model = rememberNoDiskCacheImageRequest(cand.url),
                                        contentDescription = "${cand.source} ${cand.lang}",

                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .width(64.dp)
                                            .height(94.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .then(
                                                if (isSelected) {
                                                    Modifier.border(
                                                        width = 2.dp,
                                                        color = MaterialTheme.colorScheme.primary,
                                                        shape = RoundedCornerShape(6.dp),
                                                    )
                                                } else {
                                                    Modifier
                                                },
                                            ),
                                    )
                                    Text(
                                        text = "${cand.source}·${cand.lang.uppercase()}",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                    } else if (allCandidates.isNotEmpty()) {
                        Text(
                            text = "Sin carátulas para este filtro. Cambia fuente o idioma a 'Todas'.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    var singleActionMode by remember { mutableStateOf("cover") } // "cover", "details", "episodes"
                    var splitMenuExpanded by remember { mutableStateOf(false) }

                    // Split Button: Acción rápida + desplegable
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val actionLabel = when (singleActionMode) {
                                "details" -> "Solo Details"
                                "episodes" -> "Solo Episodes"
                                else -> "Solo Cover"
                            }
                            val actionEnabled = !isSaving && when (singleActionMode) {
                                "details" -> true
                                "episodes" -> meta.episodes.isNotEmpty()
                                else -> !activeCoverUrl.isNullOrBlank()
                            }

                            OutlinedButton(
                                enabled = actionEnabled,
                                onClick = {
                                    scope.launch {
                                        isSaving = true
                                        val validSeason = selectedSeason.coerceAtLeast(1)
                                        when (singleActionMode) {
                                            "details" -> {
                                                val res = LocalMetadataFetcher.saveDetailsJson(
                                                    anime = anime,
                                                    title = chosenTitle,
                                                    author = meta.author.ifBlank { meta.studio },
                                                    artist = meta.studio,
                                                    description = meta.description,
                                                    genres = meta.genres,
                                                    status = meta.status,
                                                    season = validSeason,
                                                )
                                                AnimeSeasonStore.setSeason(context, anime, validSeason)
                                                res.onSuccess {
                                                    context.toast("details.json guardado")
                                                    onApplyMetadata(
                                                        chosenTitle,
                                                        meta.author.ifBlank { meta.studio },
                                                        meta.studio,
                                                        meta.description,
                                                        meta.genres,
                                                        meta.status,
                                                        false,
                                                        validSeason,
                                                    )
                                                }.onFailure { err ->
                                                    context.toast("Error: ${err.message}")
                                                }
                                            }
                                            "episodes" -> {
                                                val res = LocalMetadataFetcher.saveEpisodesOnly(
                                                    anime = anime,
                                                    episodes = meta.episodes,
                                                )
                                                res.onSuccess { msg -> context.toast(msg) }
                                                    .onFailure { err -> context.toast("Error: ${err.message}") }
                                            }
                                            else -> {
                                                val res = LocalMetadataFetcher.saveFilesToAnimeDir(
                                                    anime = anime,
                                                    episodes = emptyList(),
                                                    coverUrl = activeCoverUrl,
                                                )
                                                res.onSuccess { context.toast("cover.data guardado") }
                                                    .onFailure { err -> context.toast("Error: ${err.message}") }
                                            }
                                        }
                                        isSaving = false
                                    }
                                },
                                shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp, topEnd = 4.dp, bottomEnd = 4.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = actionLabel,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            OutlinedButton(
                                enabled = !isSaving,
                                onClick = { splitMenuExpanded = true },
                                shape = RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 20.dp, bottomEnd = 20.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text("▼")
                            }
                        }

                        androidx.compose.material3.DropdownMenu(
                            expanded = splitMenuExpanded,
                            onDismissRequest = { splitMenuExpanded = false },
                        ) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("Solo Cover (cover.data)") },
                                onClick = {
                                    singleActionMode = "cover"
                                    splitMenuExpanded = false
                                },
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("Solo Details (details.json)") },
                                onClick = {
                                    singleActionMode = "details"
                                    splitMenuExpanded = false
                                },
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("Solo Episodes (episodes.json)") },
                                onClick = {
                                    singleActionMode = "episodes"
                                    splitMenuExpanded = false
                                },
                            )
                        }
                    }

                    // Selector de temporada + desplegable con todas las temporadas
                    var seasonDropdownExpanded by remember { mutableStateOf(false) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = selectedSeason.toString(),
                            onValueChange = { input ->
                                val num = input.filter { it.isDigit() }.toIntOrNull()
                                if (num != null && num >= 0) {
                                    selectedSeason = num
                                } else if (input.isEmpty()) {
                                    selectedSeason = 1
                                }
                            },
                            modifier = Modifier.width(105.dp),
                            singleLine = true,
                            label = { Text("Temporada") },
                        )

                        if (meta.seasons.isNotEmpty()) {
                            Box(modifier = Modifier.weight(1f)) {
                                OutlinedButton(
                                    onClick = { seasonDropdownExpanded = true },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    val currentLabel = meta.seasons.firstOrNull { it.seasonNumber == selectedSeason }
                                        ?.let { "T${it.seasonNumber} · ${it.name}" }
                                        ?: "Temporada $selectedSeason"
                                    Text(
                                        text = "$currentLabel ▼",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                androidx.compose.material3.DropdownMenu(
                                    expanded = seasonDropdownExpanded,
                                    onDismissRequest = { seasonDropdownExpanded = false },
                                ) {
                                    meta.seasons.forEach { s ->
                                        androidx.compose.material3.DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = "T${s.seasonNumber} · ${s.name} (${s.episodeCount} ep.)",
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            },
                                            onClick = {
                                                seasonDropdownExpanded = false
                                                selectedSeason = s.seasonNumber
                                                loadDetailsFor(selectedItem!!, s.seasonNumber)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Búsqueda manual de portada en Bangumi
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = manualBgmQuery,
                            onValueChange = { manualBgmQuery = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            label = { Text("Bangumi (JP o ID)") },
                        )
                        OutlinedButton(
                            onClick = {
                                val q = manualBgmQuery.trim()
                                if (q.isNotEmpty()) {
                                    loadDetailsFor(selectedItem!!, selectedSeason, bgmOverride = q)
                                }
                            },
                        ) {
                            Text("Buscar")
                        }
                    }
                } else {
                    if (searchResults.isEmpty()) {
                        Text(
                            text = "Sin resultados. Prueba con otro nombre o cambia entre Serie / Película.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(320.dp),
                            contentPadding = PaddingValues(2.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(searchResults) { item ->
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { loadDetailsFor(item, detectedSeason) },
                                ) {
                                    Column {
                                                                                AsyncImage(
                                            model = rememberNoDiskCacheImageRequest(item.posterUrl),
                                            contentDescription = item.title,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .aspectRatio(2f / 3f),
                                        )
                                        Column(modifier = Modifier.padding(4.dp)) {
                                            Text(
                                                text = item.title,
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = item.year,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (resolvedMetadata != null) {
                Button(
                    enabled = !isSaving,
                    onClick = {
                        val meta = resolvedMetadata ?: return@Button
                        val chosenTitle = when (titleFormat) {
                            "native" -> meta.titleNative.ifBlank { meta.titleRomaji.ifBlank { meta.titleEs } }
                            "es" -> meta.titleEs.ifBlank { meta.titleRomaji.ifBlank { meta.titleNative } }
                            else -> meta.titleRomaji.ifBlank { meta.titleEs.ifBlank { meta.titleNative } }
                        }
                        val allCandidates = meta.coverCandidates.ifEmpty {
                            buildList {
                                meta.tvdbCoverUrl?.takeIf { it.isNotBlank() }?.let {
                                    add(LocalMetadataFetcher.CoverCandidate(it, "TVDB", "en"))
                                }
                                meta.tmdbCoverUrl?.takeIf { it.isNotBlank() }?.let {
                                    add(LocalMetadataFetcher.CoverCandidate(it, "TMDB", "en"))
                                }
                                meta.bangumiCoverUrl?.takeIf { it.isNotBlank() }?.let {
                                    add(LocalMetadataFetcher.CoverCandidate(it, "Bangumi", "ja"))
                                }
                            }
                        }
                        val activeCoverUrl = selectedCoverUrl ?: allCandidates.firstOrNull()?.url

                        scope.launch {
                            isSaving = true
                            val validSeason = selectedSeason.coerceAtLeast(1)
                            LocalMetadataFetcher.saveDetailsJson(
                                anime = anime,
                                title = chosenTitle,
                                author = meta.author.ifBlank { meta.studio },
                                artist = meta.studio,
                                description = meta.description,
                                genres = meta.genres,
                                status = meta.status,
                                season = validSeason,
                            )
                            AnimeSeasonStore.setSeason(context, anime, validSeason)
                            val result = LocalMetadataFetcher.saveFilesToAnimeDir(
                                anime = anime,
                                episodes = meta.episodes,
                                coverUrl = activeCoverUrl,
                            )
                            isSaving = false
                            if (result.isSuccess) {
                                context.toast(result.getOrNull().orEmpty())
                                onApplyMetadata(
                                    chosenTitle,
                                    meta.author.ifBlank { meta.studio },
                                    meta.studio,
                                    meta.description,
                                    meta.genres,
                                    meta.status,
                                    !activeCoverUrl.isNullOrBlank(),
                                    validSeason,
                                )
                                onDismissRequest()
                            } else {
                                context.toast("Error guardando archivos: ${result.exceptionOrNull()?.message}")
                            }
                        }
                    },
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text("Aplicar y Guardar")
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    clearMetadataSearchTempCache(context)
                    onDismissRequest()
                },
                enabled = !isSaving,
            ) {
                Text("Cancelar")
            }
        },
    )
}
