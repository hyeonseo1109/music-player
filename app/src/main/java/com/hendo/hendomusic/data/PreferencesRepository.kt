package com.hendo.hendomusic.data

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore("settings")

enum class ThemeMode { DARK, LIGHT, SYSTEM }
enum class ScanMode { MEDIA_STORE, SELECTED_FOLDERS }

data class AppSettings(
    val onboardingDone: Boolean = false,
    val theme: ThemeMode = ThemeMode.DARK,
    val scanMode: ScanMode = ScanMode.MEDIA_STORE,
    val sort: String = "TITLE",
    val floatingLyrics: Boolean = false,
    val floatingLines: Int = 2,
    val floatingFontSize: Int = 16,
    val floatingAlpha: Float = .72f,
    val overlayX: Int = 24,
    val overlayY: Int = 240,
    val keepScreenOn: Boolean = false,
    val trackListening: Boolean = true,
    val coverLyricsPreview: Boolean = true,
    val lastMainTab: String = "library",
    val albumGridMode: Boolean = true,
    val albumGridColumns: Int = 2,
    val folderGridMode: Boolean = true,
    val folderGridColumns: Int = 2,
    val treeUris: Set<String> = emptySet(),
    val playbackRepeatMode: Int = 0,
    val openPlayerOnPlay: Boolean = true,
    val ambientLightEnabled: Boolean = false,
    val recentSortAscending: Boolean = false,
    val albumAddedAscending: Boolean = true,
    val favoriteAddedAscending: Boolean = true,
)

class PreferencesRepository(private val context: Context) {
    private object Keys {
        val onboarding = booleanPreferencesKey("onboarding")
        val theme = stringPreferencesKey("theme")
        val scanMode = stringPreferencesKey("scan_mode")
        val sort = stringPreferencesKey("sort")
        val floating = booleanPreferencesKey("floating")
        val lines = intPreferencesKey("floating_lines")
        val fontSize = intPreferencesKey("floating_font_size")
        val alpha = floatPreferencesKey("floating_alpha")
        val x = intPreferencesKey("overlay_x")
        val y = intPreferencesKey("overlay_y")
        val keepOn = booleanPreferencesKey("keep_on")
        val trackListening = booleanPreferencesKey("track_listening")
        val coverLyricsPreview = booleanPreferencesKey("cover_lyrics_preview")
        val lastMainTab = stringPreferencesKey("last_main_tab")
        val albumGridMode = booleanPreferencesKey("album_grid_mode")
        val albumGridColumns = intPreferencesKey("album_grid_columns")
        val folderGridMode = booleanPreferencesKey("folder_grid_mode")
        val folderGridColumns = intPreferencesKey("folder_grid_columns")
        val trees = stringSetPreferencesKey("tree_uris")
        val playbackRepeatMode = intPreferencesKey("playback_repeat_mode")
        val openPlayerOnPlay = booleanPreferencesKey("open_player_on_play")
        val ambientLightEnabled = booleanPreferencesKey("ambient_light_enabled")
        val recentSortAscending = booleanPreferencesKey("recent_sort_ascending")
        val albumAddedAscending = booleanPreferencesKey("album_added_ascending")
        val favoriteAddedAscending = booleanPreferencesKey("favorite_added_ascending")
    }
    val settings = context.dataStore.data.map { p ->
        AppSettings(
            p[Keys.onboarding] ?: false,
            runCatching { ThemeMode.valueOf(p[Keys.theme] ?: "DARK") }.getOrDefault(ThemeMode.DARK),
            runCatching { ScanMode.valueOf(p[Keys.scanMode] ?: "MEDIA_STORE") }.getOrDefault(ScanMode.MEDIA_STORE),
            p[Keys.sort] ?: "TITLE", p[Keys.floating] ?: false, p[Keys.lines] ?: 2,
            p[Keys.fontSize] ?: 16, p[Keys.alpha] ?: .72f, p[Keys.x] ?: 24, p[Keys.y] ?: 240,
            p[Keys.keepOn] ?: false, p[Keys.trackListening] ?: true, p[Keys.coverLyricsPreview] ?: true,
            p[Keys.lastMainTab] ?: "library", p[Keys.albumGridMode] ?: true, (p[Keys.albumGridColumns] ?: 2).coerceIn(2, 4), p[Keys.folderGridMode] ?: true, (p[Keys.folderGridColumns] ?: 2).coerceIn(2, 4), p[Keys.trees] ?: emptySet(),
            (p[Keys.playbackRepeatMode] ?: 0).takeIf { it in 0..2 } ?: 0,
            p[Keys.openPlayerOnPlay] ?: true,
            p[Keys.ambientLightEnabled] ?: false,
            p[Keys.recentSortAscending] ?: false,
            p[Keys.albumAddedAscending] ?: true,
            p[Keys.favoriteAddedAscending] ?: true,
        )
    }
    suspend fun completeOnboarding() = context.dataStore.edit { it[Keys.onboarding] = true }
    suspend fun setTheme(value: ThemeMode) = context.dataStore.edit { it[Keys.theme] = value.name }
    suspend fun setScanMode(value: ScanMode) = context.dataStore.edit { it[Keys.scanMode] = value.name }
    suspend fun setSort(value: String) = context.dataStore.edit { it[Keys.sort] = value }
    suspend fun setFloating(value: Boolean) = context.dataStore.edit { it[Keys.floating] = value }
    suspend fun setFloatingLines(value: Int) = context.dataStore.edit { it[Keys.lines] = value.coerceIn(1, 3) }
    suspend fun setKeepScreenOn(value: Boolean) = context.dataStore.edit { it[Keys.keepOn] = value }
    suspend fun setTrackListening(value: Boolean) = context.dataStore.edit { it[Keys.trackListening] = value }
    suspend fun setCoverLyricsPreview(value: Boolean) = context.dataStore.edit { it[Keys.coverLyricsPreview] = value }
    suspend fun setLastMainTab(value: String) = context.dataStore.edit { it[Keys.lastMainTab] = value }
    suspend fun setAlbumGridMode(value: Boolean) = context.dataStore.edit { it[Keys.albumGridMode] = value }
    suspend fun setAlbumGridColumns(value: Int) = context.dataStore.edit { it[Keys.albumGridColumns] = value.coerceIn(2, 4) }
    suspend fun setFolderGridMode(value: Boolean) = context.dataStore.edit { it[Keys.folderGridMode] = value }
    suspend fun setFolderGridColumns(value: Int) = context.dataStore.edit { it[Keys.folderGridColumns] = value.coerceIn(2, 4) }
    suspend fun setPlaybackRepeatMode(value: Int) = context.dataStore.edit {
        it[Keys.playbackRepeatMode] = value.takeIf { mode -> mode in 0..2 } ?: 0
    }
    suspend fun setOpenPlayerOnPlay(value: Boolean) = context.dataStore.edit { it[Keys.openPlayerOnPlay] = value }
    suspend fun setAmbientLightEnabled(value: Boolean) = context.dataStore.edit { it[Keys.ambientLightEnabled] = value }
    suspend fun setRecentSortAscending(value: Boolean) = context.dataStore.edit { it[Keys.recentSortAscending] = value }
    suspend fun setAlbumAddedAscending(value: Boolean) = context.dataStore.edit { it[Keys.albumAddedAscending] = value }
    suspend fun setFavoriteAddedAscending(value: Boolean) = context.dataStore.edit { it[Keys.favoriteAddedAscending] = value }
    suspend fun setOverlayPosition(x: Int, y: Int) = context.dataStore.edit { it[Keys.x] = x; it[Keys.y] = y }
    suspend fun addTree(uri: String) = context.dataStore.edit { it[Keys.trees] = (it[Keys.trees] ?: emptySet()) + uri }
}
