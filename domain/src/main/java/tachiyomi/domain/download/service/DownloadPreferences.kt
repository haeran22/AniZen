package tachiyomi.domain.download.service

import tachiyomi.core.common.preference.PreferenceStore

class DownloadPreferences(
    private val preferenceStore: PreferenceStore,
) {

    fun downloadOnlyOverWifi() = preferenceStore.getBoolean(
        "pref_download_only_over_wifi_key",
        true,
    )

    fun useExternalDownloader() = preferenceStore.getBoolean("use_external_downloader", false)

    fun externalDownloaderSelection() = preferenceStore.getString(
        "external_downloader_selection",
        "",
    )

    fun autoDownloadWhileReading() = preferenceStore.getInt("auto_download_while_watching", 0)

    fun removeAfterReadSlots() = preferenceStore.getInt("remove_after_read_slots", -1)

    fun removeAfterMarkedAsSeen() = preferenceStore.getBoolean(
        "pref_remove_after_marked_as_read_key",
        false,
    )

    fun removeBookmarkedChapters() = preferenceStore.getBoolean("pref_remove_bookmarked", false)

    // AM (FILLERMARK) -->
    fun notDownloadFillermarkedItems() = preferenceStore.getBoolean("pref_no_download_fillermarked", false)
    // <-- AM (FILLERMARK)

    fun removeExcludeCategories() = preferenceStore.getStringSet(
        "remove_exclude_anime_categories",
        emptySet(),
    )

    fun downloadNewChapters() = preferenceStore.getBoolean("download_new_episode", false)

    fun downloadNewChapterCategories() = preferenceStore.getStringSet(
        "download_new_anime_categories",
        emptySet(),
    )

    fun downloadNewChapterCategoriesExclude() = preferenceStore.getStringSet(
        "download_new_anime_categories_exclude",
        emptySet(),
    )

    fun numberOfDownloads() = preferenceStore.getInt("download_slots", 1)
    fun downloadSpeedLimit() = preferenceStore.getInt("download_speed_limit", 0)

    fun concurrentDownloads() = preferenceStore.getInt("concurrent_downloads", 1)
    fun downloadThreads() = preferenceStore.getInt("download_threads", 8)

    fun alwaysUseInternalDownloader() = preferenceStore.getBoolean("always_use_internal_downloader", false)

    fun preferredDownloadAudioLanguages() = preferenceStore.getString("pref_download_audio_languages", "en, jp")
    fun preferredDownloadSubtitleLanguages() = preferenceStore.getString("pref_download_subtitle_languages", "en")

    fun downloadNewUnreadChaptersOnly() = preferenceStore.getBoolean("download_new_unread_episodes_only", false)

    // KMK -->
    fun downloadCacheRenewInterval() = preferenceStore.getInt("download_cache_renew_interval", 1)
    // KMK <--

       // ANZ -->
    fun remuxSidecarSubtitles() = preferenceStore.getBoolean("pref_remux_sidecar_subtitles", false)

    // Configuración por fuente:
    // - Hilos: 0 = Usar global (8 por defecto)
    // - Paralelas: 0 = Usar global (1 por defecto)
    // - Modo descargador: "default" = Usar global (Interno por defecto), "internal" = Interno, "external" = Externo
    fun sourceDownloadThreads(sourceId: Long) = preferenceStore.getInt("pref_source_dl_threads_$sourceId", 0)
    fun sourceConcurrentDownloads(sourceId: Long) = preferenceStore.getInt("pref_source_dl_concurrent_$sourceId", 0)
    fun sourceDownloaderMode(sourceId: Long) = preferenceStore.getString("pref_source_dl_mode_$sourceId", "default")
    fun configuredDownloadSources() = preferenceStore.getStringSet("pref_configured_download_sources", emptySet())

    fun effectiveDownloadThreads(sourceId: Long): Int {
        val custom = sourceDownloadThreads(sourceId).get()
        return if (custom > 0) custom else downloadThreads().get()
    }

    fun effectiveConcurrentDownloads(sourceId: Long): Int {
        val custom = sourceConcurrentDownloads(sourceId).get()
        return if (custom > 0) custom else concurrentDownloads().get()
    }

    fun effectiveUseExternalDownloader(sourceId: Long): Boolean {
        return when (sourceDownloaderMode(sourceId).get()) {
            "internal" -> false
            "external" -> true
            else -> useExternalDownloader().get()
        }
    }

    fun downloadFolderStructure() = preferenceStore.getString("pref_download_folder_structure", "flat")
    fun sourceDownloadFolderStructure(sourceId: Long) = preferenceStore.getString("pref_source_dl_folder_structure_$sourceId", "default")

    fun effectiveUseSubfolderStructure(sourceId: Long): Boolean {
        return when (sourceDownloadFolderStructure(sourceId).get()) {
            "flat" -> false
            "subfolder" -> true
            else -> downloadFolderStructure().get() == "subfolder"
        }
    }
    // ANZ <--
}
