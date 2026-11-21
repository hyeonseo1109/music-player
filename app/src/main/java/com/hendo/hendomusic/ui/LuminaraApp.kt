@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hendo.hendomusic.ui

import android.Manifest
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.common.Player
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import coil3.compose.AsyncImage
import com.hendo.hendomusic.MainViewModel
import com.hendo.hendomusic.MainUiState
import com.hendo.hendomusic.data.*
import com.hendo.hendomusic.library.MetadataUpdate
import com.hendo.hendomusic.lyrics.SyncedLyricLine
import com.hendo.hendomusic.lyrics.LrcCodec
import com.hendo.hendomusic.playback.PlaybackState
import kotlin.math.roundToLong
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class LibrarySelectionUi(
    val count: Int,
    val play: () -> Unit,
    val append: () -> Unit,
    val addToAlbum: () -> Unit,
    val delete: () -> Unit,
)

@Composable
fun LuminaraApp(
    viewModel: MainViewModel,
    openPlayerRequest: Int,
    requestMediaPermission: () -> Unit,
    requestOnboardingPermission: (String, (Boolean) -> Unit) -> Unit,
    requestOverlay: () -> Unit,
    chooseTree: () -> Unit,
    chooseLrc: () -> Unit,
    choosePlaylist: () -> Unit,
    exportPlaylist: (UserAlbumEntity) -> Unit,
    onFloatingChanged: (Boolean) -> Unit,
    requestDelete: (TrackEntity) -> Unit,
    requestDeleteMany: (List<TrackEntity>) -> Unit,
    requestMetadataWrite: (TrackEntity, MetadataUpdate, (String) -> Unit) -> Unit,
    requestArtworkWrite: (TrackEntity, () -> Unit, (String) -> Unit) -> Unit,
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val playback by viewModel.player.state.collectAsStateWithLifecycle()
    val settingsLoaded by viewModel.settingsLoaded.collectAsStateWithLifecycle()
    // Do not render the default onboarding state while DataStore is resolving saved permissions.
    if (!settingsLoaded) {
        PurpleAtmosphere { }
        return
    }
    if (!ui.settings.onboardingDone) {
        OnboardingScreen(requestOnboardingPermission) { viewModel.completeOnboarding() }
        return
    }
    val nav = rememberNavController()
    LaunchedEffect(openPlayerRequest) {
        if (openPlayerRequest > 0) nav.navigate("player") { launchSingleTop = true }
    }
    val startMainTab = ui.settings.lastMainTab.takeIf { it in setOf("library", "albums", "settings") } ?: "library"
    val currentRoute = nav.currentBackStackEntryAsState().value?.destination?.route
    // Child destinations opened from a search (player, queue, album picker, editors, etc.)
    // belong to the same library visit, so keep the query while those tasks are in progress.
    // Only a deliberate switch to another top-level tab starts a fresh library visit.
    LaunchedEffect(currentRoute, ui.query) {
        if (shouldClearLibrarySearch(currentRoute) && ui.query.isNotEmpty()) {
            viewModel.setQuery("")
        }
    }
    // Album and folder lists keep the mini player available after leaving the full player.
    val showChrome = currentRoute !in setOf("player", "nowLyrics/{trackId}", "lyricsSearch/{trackId}", "lyrics/{trackId}", "sync/{trackId}", "metadata/{trackId}", "trim/{trackId}", "queue")
    var librarySelection by remember { mutableStateOf<LibrarySelectionUi?>(null) }
    var selectionResetKey by remember { mutableIntStateOf(0) }
    var albumPickerTracks by remember { mutableStateOf<List<TrackEntity>>(emptyList()) }
    fun openAlbumPicker(tracks: List<TrackEntity>) {
        albumPickerTracks = tracks
        nav.navigate("albumPicker") { launchSingleTop = true }
    }
    fun returnToPlayerWithoutEditorLoop() {
        // Prefer the existing player destination so every lyrics/editor entry above it is
        // removed. If this flow was opened without a player in the stack, create one above
        // the current main-tab root rather than above the sync destination.
        if (!nav.popBackStack("player", inclusive = false)) {
            nav.navigate("player") {
                popUpTo(nav.graph.startDestinationId) { inclusive = false }
                launchSingleTop = true
            }
        }
    }
    // This observer deliberately does not consume pointer changes.  Scrollable content,
    // the name navigator and album drag/drop therefore retain first claim on gestures;
    // an unconsumed, clearly horizontal swipe on the main surface changes tabs.
    fun switchMainTab(delta: Int) {
        val tabs = listOf("library", "albums", "settings")
        val current = currentRoute?.takeIf { it in tabs } ?: return
        val target = tabs.getOrNull((tabs.indexOf(current) + delta).coerceIn(0, tabs.lastIndex)) ?: return
        if (target == current) return
        librarySelection = null
        selectionResetKey++
        viewModel.setLastMainTab(target)
        nav.navigate(target) {
            launchSingleTop = true
            popUpTo(nav.graph.startDestinationId) { saveState = true }
            restoreState = true
        }
    }
    PurpleAtmosphere {
    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        bottomBar = {
            if (showChrome) Column {
                if (librarySelection != null) {
                    LibrarySelectionBar(librarySelection!!)
                } else if (playback.current != null) MiniPlayer(playback, { nav.navigate("player") }, viewModel.player::toggle, viewModel.player::next)
                NavigationBar(containerColor = Color(0xE606030C), tonalElevation = 0.dp) {
                    NavItem(nav, currentRoute, "library", "전체 곡", Icons.Default.LibraryMusic) { librarySelection = null; selectionResetKey++; viewModel.setLastMainTab("library") }
                    NavItem(nav, currentRoute, "albums", "내 앨범", Icons.Default.Album) { librarySelection = null; selectionResetKey++; viewModel.setLastMainTab("albums") }
                    NavItem(nav, currentRoute, "settings", "설정", Icons.Default.Settings) { librarySelection = null; selectionResetKey++; viewModel.setLastMainTab("settings") }
                }
            }
        },
    ) { padding ->
        NavHost(
            nav, startDestination = startMainTab, modifier = Modifier.padding(padding).pointerInput(currentRoute) {
                var horizontalDistance = 0f
                var verticalDistance = 0f
                var switched = false
                detectDragGestures(
                    onDragEnd = {},
                    onDragCancel = {},
                    onDragStart = { horizontalDistance = 0f; verticalDistance = 0f; switched = false },
                    onDrag = { change, amount ->
                        // Only react to a gesture that no child has claimed.  The drag amount
                        // is accumulated in the pointer scope below through the event's state.
                        if (!change.isConsumed && !switched) {
                            horizontalDistance += amount.x
                            verticalDistance += amount.y
                            if (abs(horizontalDistance) > 96f && abs(horizontalDistance) > abs(verticalDistance) * 1.8f) {
                                switched = true
                                switchMainTab(if (horizontalDistance < 0f) 1 else -1)
                            }
                        }
                    },
                )
            },
            enterTransition = { fadeIn(animationSpec = tween(30)) },
            exitTransition = { fadeOut(animationSpec = tween(30)) },
            popEnterTransition = { fadeIn(animationSpec = tween(30)) },
            popExitTransition = { fadeOut(animationSpec = tween(30)) },
        ) {
            composable("library") { LibraryScreen(ui, viewModel, nav, requestDelete, requestDeleteMany, selectionResetKey, ::openAlbumPicker) { librarySelection = it } }
            composable("albums") { AlbumOrganizerScreen(ui, viewModel, { id -> nav.navigate("album/$id") }, { id -> nav.navigate("folder/$id") }, { kind -> nav.navigate("special/$kind") }) { target -> nav.navigate(if (target.folder) "folderContentPicker/${target.id}" else "albumContentPicker/${target.id}") } }
            composable("album/{albumId}") { back ->
                val id = back.arguments?.getString("albumId")?.toLongOrNull()
                val album = ui.albums.firstOrNull { it.id == id }
                val tracks by remember(id) { if (id == null) kotlinx.coroutines.flow.flowOf(emptyList()) else viewModel.observeAlbumTracks(id) }.collectAsStateWithLifecycle(emptyList())
                val displayedTracks = if (ui.settings.albumAddedAscending) tracks else tracks.asReversed()
                val localTracks = remember { mutableStateListOf<TrackEntity>() }
                var selectedIds by remember(id) { mutableStateOf<Set<String>>(emptySet()) }
                var menuTrack by remember(id) { mutableStateOf<TrackEntity?>(null) }
                var draggedTrackId by remember { mutableStateOf<String?>(null) }
                var dragOffset by remember { mutableFloatStateOf(0f) }
                var pendingTrackOrder by remember(id) { mutableStateOf<List<String>?>(null) }
                val haptics = LocalHapticFeedback.current
                val albumTrackListState = rememberLazyListState()
                val albumTrackDragScope = rememberCoroutineScope()
                LaunchedEffect(displayedTracks, draggedTrackId, pendingTrackOrder) {
                    if (draggedTrackId != null) return@LaunchedEffect
                    val databaseOrder = displayedTracks.map { it.id }
                    val pending = pendingTrackOrder
                    if (pending != null) {
                        // Do not let the pre-write Room emission snap a completed drag back.
                        if (databaseOrder == pending) pendingTrackOrder = null else return@LaunchedEffect
                    }
                    if (localTracks.map { it.id } != databaseOrder || localTracks != displayedTracks) {
                        localTracks.clear(); localTracks.addAll(displayedTracks)
                    }
                }
                fun finishTrackDrag() {
                    val order = localTracks.map { it.id }
                    // Moving the keyed LazyColumn item across the header boundary can make
                    // Compose cancel the original pointer input instead of calling onDragEnd.
                    // A cancel after a real reorder is still a completed user drop, so persist
                    // it exactly like the normal end path. A cancel without movement is a no-op.
                    if (order != displayedTracks.map { it.id }) {
                        pendingTrackOrder = order
                        val storedOrder = if (ui.settings.albumAddedAscending) order else order.asReversed()
                        id?.let { viewModel.reorderAlbumTracks(it, storedOrder) }
                    }
                    draggedTrackId = null
                    dragOffset = 0f
                }
                Column(Modifier.fillMaxSize()) {
                    TopAppBar(
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(album?.name ?: "내 앨범", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${tracks.size}곡",
                                    Modifier.padding(start = 8.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .78f),
                                )
                            }
                        },
                        navigationIcon = { IconButton({ nav.popBackStack() }) { Icon(Icons.Default.ArrowBack, "뒤로") } },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent),
                    )
                    if (selectedIds.isNotEmpty()) AlbumTrackSelectionBar(
                        count = selectedIds.size,
                        play = { localTracks.firstOrNull { it.id in selectedIds }?.let { viewModel.play(it, localTracks.filter { track -> track.id in selectedIds }); if (ui.settings.openPlayerOnPlay) nav.navigate("player") }; selectedIds = emptySet() },
                        append = { localTracks.filter { it.id in selectedIds }.forEach(viewModel.player::append); selectedIds = emptySet() },
                        addToAlbum = { openAlbumPicker(localTracks.filter { it.id in selectedIds }) },
                        remove = { id?.let { viewModel.removeFromAlbum(it, selectedIds.toList()) }; selectedIds = emptySet() },
                    )
                    if (tracks.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("이 앨범에 담긴 곡이 없습니다.") }
                    else LazyColumn(state = albumTrackListState) {
                        itemsIndexed(localTracks, key = { _, track -> track.id }) { _, track ->
                            val dragging = draggedTrackId == track.id
                            Row(Modifier.fillMaxWidth().zIndex(if (dragging) 1f else 0f).graphicsLayer { translationY = if (dragging) dragOffset else 0f }.pointerInput(track.id, localTracks.size) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { draggedTrackId = track.id; dragOffset = 0f; haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                                    onDragCancel = ::finishTrackDrag,
                                    onDragEnd = ::finishTrackDrag,
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragOffset += amount.y
                                        val rowHeight = size.height.toFloat().coerceAtLeast(1f)
                                        val from = localTracks.indexOfFirst { it.id == track.id }
                                        if (from < 0) return@detectDragGesturesAfterLongPress

                                        // Rebase after every crossed row. A start-index based
                                        // calculation becomes stale as soon as a large album
                                        // reorders its keyed LazyColumn items and caused jumps in
                                        // long albums such as the 88-track jpop album.
                                        var target = from
                                        while (dragOffset <= -rowHeight / 2f && target > 0) {
                                            target--
                                            dragOffset += rowHeight
                                        }
                                        while (dragOffset >= rowHeight / 2f && target < localTracks.lastIndex) {
                                            target++
                                            dragOffset -= rowHeight
                                        }
                                        // Reaching above the first visible row is an explicit
                                        // request for the first position. Never infer the last
                                        // position merely from leaving the dragged row's bounds.
                                        if (change.position.y <= 0f) target = 0

                                        if (target != from) {
                                            // A keyed LazyColumn normally keeps the old first
                                            // item anchored. During a top-row swap that anchor
                                            // adjustment looks like the list jumps downward.
                                            // Preserve the viewport coordinates instead, so the
                                            // rows move under the finger without scrolling.
                                            val viewportIndex = albumTrackListState.firstVisibleItemIndex
                                            val viewportOffset = albumTrackListState.firstVisibleItemScrollOffset
                                            localTracks.add(target, localTracks.removeAt(from))
                                            albumTrackDragScope.launch {
                                                albumTrackListState.scrollToItem(
                                                    viewportIndex.coerceIn(0, localTracks.lastIndex),
                                                    viewportOffset,
                                                )
                                            }
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        }
                                    },
                                )
                            }, verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.DragHandle, "길게 눌러 순서 변경", Modifier.padding(start = 8.dp))
                                MusicRow(track, track.id in selectedIds, { if (selectedIds.isEmpty()) { viewModel.play(track, localTracks); if (ui.settings.openPlayerOnPlay) nav.navigate("player") } else selectedIds = selectedIds.toggle(track.id) }, { selectedIds = selectedIds.toggle(track.id) }, { menuTrack = track })
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
                        }
                    }
                }
                menuTrack?.let { track ->
                    TrackMenu(
                        track = track,
                        vm = viewModel,
                        nav = nav,
                        requestDelete = requestDelete,
                        playQueue = localTracks,
                        openAlbumPicker = ::openAlbumPicker,
                        afterPlay = {},
                        close = { menuTrack = null },
                        removeFromAlbum = { id?.let { viewModel.removeFromAlbum(it, listOf(track.id)) } },
                    )
                }
            }
            composable("folder/{folderId}") { back ->
                val folderId = back.arguments?.getString("folderId")?.toLongOrNull()
                val folder = ui.folders.firstOrNull { it.id == folderId }
                val members = ui.albums.filter { it.folderId == folderId }.sortedBy { it.sortOrder }
                var gridMode by rememberSaveable(folderId) { mutableStateOf(ui.settings.folderGridMode) }
                var folderColumnsOpen by remember { mutableStateOf(false) }
                val localMembers = remember(folderId) { mutableStateListOf<UserAlbumEntity>() }
                var draggedAlbumId by remember(folderId) { mutableStateOf<Long?>(null) }
                var dragX by remember(folderId) { mutableFloatStateOf(0f) }
                var dragY by remember(folderId) { mutableFloatStateOf(0f) }
                var folderDragTotalY by remember(folderId) { mutableFloatStateOf(0f) }
                // Once a dragged album touches the back/header zone, move it out immediately.
                // Keeping this separate from drop handling prevents a normal reorder from being
                // mistaken for a folder exit merely because a folder exists in the root list.
                var folderExitTriggered by remember(folderId) { mutableStateOf(false) }
                var albumMenuTarget by remember(folderId) { mutableStateOf<AlbumMenuTarget?>(null) }
                var renameAlbumTarget by remember(folderId) { mutableStateOf<AlbumMenuTarget?>(null) }
                var deleteAlbumTarget by remember(folderId) { mutableStateOf<AlbumMenuTarget?>(null) }
                var artworkAlbumTarget by remember(folderId) { mutableStateOf<AlbumMenuTarget?>(null) }
                val artworkPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                    artworkAlbumTarget?.let { target -> uri?.let { viewModel.setAlbumArtwork(target.id, it.toString()) } }
                    artworkAlbumTarget = null
                }
                val density = LocalDensity.current
                val haptics = LocalHapticFeedback.current
                LaunchedEffect(members, draggedAlbumId) {
                    // Compare full entities so artwork/name changes repaint immediately even
                    // when folder membership and ordering are unchanged.
                    if (draggedAlbumId == null && localMembers != members) {
                        localMembers.clear(); localMembers.addAll(members)
                    }
                }
                Column(Modifier.fillMaxSize()) {
                    TopAppBar({ Text(folder?.name ?: "앨범 폴더") }, navigationIcon = { IconButton({ nav.popBackStack() }) { Icon(Icons.Default.ArrowBack, "뒤로") } }, actions = { if (gridMode) Box { TextButton({ folderColumnsOpen = true }) { Text("${ui.settings.folderGridColumns}열"); Icon(Icons.Default.ArrowDropDown, null) }; DropdownMenu(folderColumnsOpen, { folderColumnsOpen = false }) { (2..4).forEach { count -> DropdownMenuItem({ Text("${count}열") }, { viewModel.setFolderGridColumns(count); folderColumnsOpen = false }) } } }; IconButton({ gridMode = !gridMode; viewModel.setFolderGridMode(gridMode) }) { Icon(if (gridMode) Icons.Default.ViewList else Icons.Default.GridView, if (gridMode) "목록형 보기" else "앨범형 보기") } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent))
                    if (members.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("이 폴더에 담긴 앨범이 없습니다.") }
                    else if (gridMode) LazyVerticalGrid(columns = GridCells.Fixed(ui.settings.folderGridColumns), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        gridItems(localMembers, key = { it.id }) { album ->
                            val dragging = draggedAlbumId == album.id
                            Surface(Modifier.fillMaxWidth().zIndex(if (dragging) 2f else 0f).graphicsLayer { translationX = if (dragging) dragX else 0f; translationY = if (dragging) dragY else 0f; scaleX = if (dragging) 1.04f else 1f; scaleY = if (dragging) 1.04f else 1f }.pointerInput(album.id, localMembers.size) { detectDragGesturesAfterLongPress(onDragStart = { draggedAlbumId = album.id; dragX = 0f; dragY = 0f; folderDragTotalY = 0f; folderExitTriggered = false; haptics.performHapticFeedback(HapticFeedbackType.LongPress) }, onDrag = { change, amount -> change.consume(); dragX += amount.x; dragY += amount.y; folderDragTotalY += amount.y; if (!folderExitTriggered && folderDragTotalY < -with(density) { 120.dp.toPx() }) { folderExitTriggered = true; viewModel.moveAlbumToRoot(album.id); nav.popBackStack() } }, onDragCancel = { draggedAlbumId = null; dragX = 0f; dragY = 0f; folderDragTotalY = 0f; folderExitTriggered = false }, onDragEnd = { val from = localMembers.indexOfFirst { it.id == album.id }; val target = (from + (dragX / with(density) { 132.dp.toPx() }).roundToInt() + (dragY / with(density) { 160.dp.toPx() }).roundToInt() * 2).coerceIn(localMembers.indices); if (!folderExitTriggered && from >= 0 && target != from) { localMembers.add(target, localMembers.removeAt(from)); folderId?.let { viewModel.reorderAlbums(localMembers.map { item -> item.id }, it) } }; draggedAlbumId = null; dragX = 0f; dragY = 0f; folderDragTotalY = 0f; folderExitTriggered = false } ) }.clickable { nav.navigate("album/${album.id}") }, shape = RoundedCornerShape(18.dp), color = Color.Transparent) {
                                Column(Modifier.padding(10.dp)) {
                                    AlbumArtworkThumbnail(album, viewModel, Modifier.fillMaxWidth().aspectRatio(1f))
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        AlbumTitleWithCount(album, viewModel, Modifier.weight(1f), MaterialTheme.typography.titleSmall)
                                        IconButton({ albumMenuTarget = AlbumMenuTarget(album.id, album.name, false) }) { Icon(Icons.Default.MoreVert, "앨범 더보기") }
                                    }
                                }
                            }
                        }
                    } else LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(localMembers, key = { it.id }) { album ->
                            ListItem(headlineContent = { AlbumTitleWithCount(album, viewModel) }, leadingContent = { AlbumArtworkThumbnail(album, viewModel, Modifier.size(54.dp)) }, trailingContent = { IconButton({ albumMenuTarget = AlbumMenuTarget(album.id, album.name, false) }) { Icon(Icons.Default.MoreVert, "앨범 더보기") } }, modifier = Modifier.fillMaxWidth().pointerInput(album.id, localMembers.size) { detectDragGesturesAfterLongPress(onDragStart = { draggedAlbumId = album.id; dragY = 0f; folderDragTotalY = 0f; folderExitTriggered = false; haptics.performHapticFeedback(HapticFeedbackType.LongPress) }, onDrag = { change, amount -> change.consume(); dragY += amount.y; folderDragTotalY += amount.y; if (!folderExitTriggered && folderDragTotalY < -with(density) { 120.dp.toPx() }) { folderExitTriggered = true; viewModel.moveAlbumToRoot(album.id); nav.popBackStack() } }, onDragCancel = { draggedAlbumId = null; folderDragTotalY = 0f; folderExitTriggered = false }, onDragEnd = { val from = localMembers.indexOfFirst { it.id == album.id }; val target = (from + (dragY / with(density) { 72.dp.toPx() }).roundToInt()).coerceIn(localMembers.indices); if (!folderExitTriggered && from >= 0 && target != from) { localMembers.add(target, localMembers.removeAt(from)); folderId?.let { viewModel.reorderAlbums(localMembers.map { item -> item.id }, it) } }; draggedAlbumId = null; folderDragTotalY = 0f; folderExitTriggered = false } ) }.clickable { nav.navigate("album/${album.id}") }, colors = ListItemDefaults.colors(containerColor = Color.Transparent))
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .58f))
                        }
                    }
                }
                albumMenuTarget?.let { target ->
                    AlbumMenuSheet(target, { albumMenuTarget = null }, { renameAlbumTarget = target; albumMenuTarget = null }, { artworkAlbumTarget = target; albumMenuTarget = null; artworkPicker.launch("image/*") }, { viewModel.setAlbumArtwork(target.id, null); albumMenuTarget = null }, { viewModel.setAlbumArtwork(target.id, ""); albumMenuTarget = null }, { deleteAlbumTarget = target; albumMenuTarget = null }, { albumMenuTarget = null; nav.navigate(if (target.folder) "folderContentPicker/${target.id}" else "albumContentPicker/${target.id}") })
                }
                renameAlbumTarget?.let { target ->
                    var name by remember(target.id) { mutableStateOf(target.name) }
                    AlertDialog(onDismissRequest = { renameAlbumTarget = null }, title = { Text("앨범 이름 변경") }, text = { OutlinedTextField(name, { name = it }, singleLine = true) }, confirmButton = { TextButton({ if (name.isNotBlank()) { viewModel.renameAlbum(target.id, name.trim()); renameAlbumTarget = null } }) { Text("저장") } }, dismissButton = { TextButton({ renameAlbumTarget = null }) { Text("취소") } })
                }
                deleteAlbumTarget?.let { target ->
                    AlertDialog(onDismissRequest = { deleteAlbumTarget = null }, title = { Text("앨범을 삭제할까요?") }, text = { Text("앨범 안의 음악 파일은 삭제되지 않습니다.") }, confirmButton = { TextButton({ viewModel.deleteAlbum(target.id); deleteAlbumTarget = null }) { Text("삭제") } }, dismissButton = { TextButton({ deleteAlbumTarget = null }) { Text("취소") } })
                }
            }
            composable("special/{kind}") { back ->
                val kind = back.arguments?.getString("kind")
                val name = if (kind == "favorites") "좋아요한 곡" else "많이 들은 곡"
                val specialTracks = if (kind == "favorites") {
                    sortFavoriteTracks(ui.tracks.filter { it.isFavorite }, ui.settings.favoriteAddedAscending)
                } else ui.tracks.filter { it.playCount > 0 }.sortedWith(compareByDescending<TrackEntity> { it.playCount }.thenBy { it.title.lowercase() })
                SpecialAlbumTracksScreen(name, specialTracks, ui.settings.favoriteAddedAscending, viewModel, nav, requestDelete, { if (ui.settings.openPlayerOnPlay) nav.navigate("player") }, ::openAlbumPicker) { nav.popBackStack() }
            }
            composable("settings") { SettingsScreen(ui, viewModel, requestMediaPermission, requestOverlay, chooseTree, choosePlaylist, exportPlaylist, onFloatingChanged) }
            composable("albumPicker") { AlbumPickerScreen(ui.albums, viewModel, albumPickerTracks, { albumPickerTracks = emptyList(); nav.popBackStack() }) { album -> albumPickerTracks.forEach { viewModel.addToAlbum(album.id, it.id) }; albumPickerTracks = emptyList(); nav.popBackStack() } }
            composable("albumContentPicker/{albumId}") { back ->
                val id = back.arguments?.getString("albumId")?.toLongOrNull() ?: 0L
                TrackContentPickerScreen(ui, viewModel, "곡 추가하기") { ids -> ids.forEach { viewModel.addToAlbum(id, it) }; nav.popBackStack() }
            }
            composable("folderContentPicker/{folderId}") { back ->
                val id = back.arguments?.getString("folderId")?.toLongOrNull() ?: 0L
                AlbumContentPickerScreen(ui, viewModel, "앨범 추가하기") { albumId -> viewModel.moveAlbumToFolder(albumId, id); nav.popBackStack() }
            }
            composable("player") { NowPlayingScreen(playback, viewModel, nav, ui, ::openAlbumPicker) }
            composable("nowLyrics/{trackId}") { back ->
                NowPlayingLyricsScreen(back.arguments?.getString("trackId").orEmpty(), playback.positionMs, viewModel) { nav.popBackStack() }
            }
            composable("queue") {
                ReorderableQueueScreen(
                    state = playback,
                    viewModel = viewModel,
                    back = { nav.popBackStack() },
                    addToAlbum = { track -> openAlbumPicker(listOf(track)) },
                    editTrack = { track -> nav.navigate("metadata/${track.id}") },
                )
            }
            composable("lyricsSearch/{trackId}") { back ->
                val trackId = back.arguments?.getString("trackId").orEmpty()
                ui.tracks.find { it.id == trackId }?.let { track ->
                    LyricsSearchScreen(track, viewModel, { nav.popBackStack() }) { nav.navigate("lyrics/$trackId") }
                }
            }
            composable("lyrics/{trackId}") { back ->
                val trackId = back.arguments?.getString("trackId").orEmpty()
                LyricsEditorScreen(trackId, viewModel, chooseLrc, { nav.popBackStack() }) { nav.navigate("sync/$trackId") }
            }
            composable("sync/{trackId}") { back ->
                LyricsSyncScreen(
                    trackId = back.arguments?.getString("trackId").orEmpty(),
                    viewModel = viewModel,
                    back = { nav.popBackStack() },
                    saved = ::returnToPlayerWithoutEditorLoop,
                )
            }
            composable("metadata/{trackId}") { back ->
                MetadataEditorScreen(back.arguments?.getString("trackId").orEmpty(), ui, viewModel, requestMetadataWrite, requestArtworkWrite) { nav.popBackStack() }
            }
            composable("trim/{trackId}") { back ->
                val trackId = back.arguments?.getString("trackId").orEmpty()
                ui.tracks.firstOrNull { it.id == trackId }?.let { track ->
                    AudioTrimScreen(track, viewModel) { nav.popBackStack() }
                }
            }
        }
    } }
}

private fun Set<String>.toggle(id: String): Set<String> = if (id in this) this - id else this + id

@Composable
private fun TrackContentPickerScreen(ui: MainUiState, vm: MainViewModel, title: String, done: (List<String>) -> Unit) {
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    Column(Modifier.fillMaxSize()) {
        TopAppBar({ Text(title) }, actions = { TextButton({ done(selected.toList()) }, enabled = selected.isNotEmpty()) { Text("추가") } })
        LazyColumn { items(ui.tracks, key = { it.id }) { track ->
            ListItem(headlineContent = { Text(track.title) }, supportingContent = { Text(track.artist) }, leadingContent = { Checkbox(track.id in selected, { selected = if (track.id in selected) selected - track.id else selected + track.id }) }, modifier = Modifier.clickable { selected = if (track.id in selected) selected - track.id else selected + track.id })
            HorizontalDivider()
        } }
    }
}

@Composable
private fun AlbumContentPickerScreen(ui: MainUiState, vm: MainViewModel, title: String, done: (Long) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        TopAppBar({ Text(title) })
        LazyColumn { items(ui.albums.filter { it.folderId == null }, key = { it.id }) { album ->
            ListItem(headlineContent = { Text(album.name) }, supportingContent = { Text("앨범") }, leadingContent = { AlbumArtworkThumbnail(album, vm, Modifier.size(54.dp)) }, modifier = Modifier.clickable { done(album.id) })
            HorizontalDivider()
        } }
    }
}

@Composable private fun AlbumTrackSelectionBar(count: Int, play: () -> Unit, append: () -> Unit, addToAlbum: () -> Unit, remove: () -> Unit, removeLabel: String = "앨범에서 삭제") {
    Surface(color = Color.Transparent, modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp).purpleGlass(18)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${count}곡", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(end = 6.dp))
            SelectionAction(Icons.Default.PlayArrow, "재생", play)
            SelectionAction(Icons.Default.PlaylistAdd, "현재재생목록 추가", append)
            SelectionAction(Icons.Default.Add, "내앨범 추가", addToAlbum)
            SelectionAction(Icons.Default.RemoveCircleOutline, removeLabel, remove, destructive = true)
        }
    }
}

@Composable private fun OnboardingScreen(requestPermission: (String, (Boolean) -> Unit) -> Unit, done: () -> Unit) {
    val context = LocalContext.current
    val audioGranted = hasAudioPermission(context)
    val notificationGranted = hasNotificationPermission(context)
    // Overlay is a feature-specific special access, not an app-entry requirement. It is asked
    // only when the user enables floating lyrics in Settings, never every time the app launches.
    // Rejected runtime audio/notification permissions deliberately keep onboarding incomplete.
    if (audioGranted && notificationGranted) {
        // Do not compose even one frame of the permission page when the permission has
        // already been accepted. This avoids the brief onboarding flash at app launch.
        LaunchedEffect(Unit) { done() }
        return
    }
    val initialStep = remember {
        when {
            !audioGranted -> 0
            !notificationGranted -> 1
            else -> 0
        }
    }
    var step by remember { mutableIntStateOf(initialStep) }
    var permissionDenied by remember { mutableStateOf(false) }
    val items = listOf(
        Triple(Icons.Default.LibraryMusic, "음악 및 오디오", "휴대폰의 로컬 음악 라이브러리를 읽습니다."),
        Triple(Icons.Default.Notifications, "알림 및 미디어 컨트롤", "백그라운드 재생과 잠금화면 제어에 필요합니다."),
    )
    PurpleAtmosphere { Box(Modifier.fillMaxSize().padding(28.dp)) {
        Column(Modifier.align(Alignment.Center)) {
            Icon(items[step].first, null, Modifier.size(72.dp), Color(0xFFB69CFF))
            Spacer(Modifier.height(28.dp)); Text("HENDOMUSIC", style = MaterialTheme.typography.labelLarge, color = Color(0xFFB69CFF))
            Text(items[step].second, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = Color.White)
            Spacer(Modifier.height(12.dp)); Text(items[step].third, color = Color(0xFFCEC3DD))
            Spacer(Modifier.height(32.dp))
            Button(onClick = {
                when (step) {
                    0 -> requestPermission(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE) { granted ->
                        permissionDenied = !granted
                        if (granted) step++
                    }
                    1 -> if (Build.VERSION.SDK_INT >= 33) requestPermission(Manifest.permission.POST_NOTIFICATIONS) { granted ->
                        permissionDenied = !granted
                        if (granted) step++
                    } else step++
                    else -> done()
                }
            }, Modifier.fillMaxWidth().height(54.dp)) { Text("권한 요청 후 다음") }
            if (permissionDenied) Text("권한을 허용해야 이 단계를 진행할 수 있습니다.", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 10.dp))
        }
    } }
}

internal fun shouldClearLibrarySearch(route: String?): Boolean = route == "albums" || route == "settings"

@Composable private fun RowScope.NavItem(nav: NavHostController, current: String?, route: String, label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, beforeNavigate: () -> Unit = {}) {
    NavigationBarItem(selected = current == route, onClick = { beforeNavigate(); nav.navigate(route) { launchSingleTop = true; popUpTo("library") } }, icon = { Icon(icon, null) }, label = { Text(label) })
}

@Composable private fun LibraryScreen(ui: com.hendo.hendomusic.MainUiState, vm: MainViewModel, nav: NavHostController, requestDelete: (TrackEntity) -> Unit, requestDeleteMany: (List<TrackEntity>) -> Unit, selectionResetKey: Int, openAlbumPicker: (List<TrackEntity>) -> Unit, updateSelection: (LibrarySelectionUi?) -> Unit) {
    var sortOpen by remember { mutableStateOf(false) }
    var menuTrack by remember { mutableStateOf<TrackEntity?>(null) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var deleteSelectedConfirm by remember { mutableStateOf(false) }
    val selectedTracks = ui.visibleTracks.filter { it.id in selectedIds }
    LaunchedEffect(selectionResetKey) { selectedIds = emptySet(); deleteSelectedConfirm = false }
    fun toggleSelection(track: TrackEntity) {
        selectedIds = if (track.id in selectedIds) selectedIds - track.id else selectedIds + track.id
    }
    fun playSelectedTracks() {
        selectedTracks.firstOrNull()?.let {
            vm.play(it, selectedTracks)
            if (ui.settings.openPlayerOnPlay) nav.navigate("player") { launchSingleTop = true }
        }
        selectedIds = emptySet()
    }
    LaunchedEffect(selectedTracks) {
        updateSelection(
            selectedTracks.takeIf { it.isNotEmpty() }?.let { tracks ->
                LibrarySelectionUi(
                    count = tracks.size,
                    play = ::playSelectedTracks,
                    append = { tracks.forEach(vm.player::append); selectedIds = emptySet() },
                    addToAlbum = { openAlbumPicker(tracks) },
                    delete = { deleteSelectedConfirm = true },
                )
            },
        )
    }
    DisposableEffect(Unit) { onDispose { updateSelection(null) } }
    // The search results are debounced. Keep the IME's composition and cursor locally
    // instead of feeding the delayed value back into a Korean text field.
    var searchField by remember { mutableStateOf(TextFieldValue(ui.query, TextRange(ui.query.length))) }
    LaunchedEffect(ui.query) {
        if (ui.query != searchField.text) searchField = TextFieldValue(ui.query, TextRange(ui.query.length))
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("내 음악", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            IconButton(onClick = { vm.scan() }) { Icon(Icons.Default.Refresh, "다시 검색") }
        }
        HeaderGradientDivider()
        OutlinedTextField(value = searchField, onValueChange = { value -> searchField = value; vm.setQuery(value.text) }, leadingIcon = { Icon(Icons.Default.Search, null) }, trailingIcon = { if (searchField.text.isNotEmpty()) IconButton({ searchField = TextFieldValue(""); vm.setQuery("") }) { Icon(Icons.Default.Close, "검색 지우기") } }, placeholder = { Text("곡, 가수, 앨범 또는 초성 검색") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).onFocusChanged { if (it.isFocused) selectedIds = emptySet() }, shape = RoundedCornerShape(18.dp))
        Row(Modifier.fillMaxWidth().height(54.dp).padding(horizontal = 18.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(if (selectedTracks.isEmpty()) "${ui.visibleTracks.size}곡" else "${selectedTracks.size}곡", color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (selectedTracks.isEmpty()) Box { TextButton(onClick = { sortOpen = true }) { Icon(Icons.Default.Sort, null); Text(sortLabel(ui.settings.sort)) }
                    DropdownMenu(sortOpen, { sortOpen = false }) { listOf("TITLE" to "이름 순", "RECENT" to "최근 추가", "PLAYED" to "최근 들은 순", "COUNT" to "많이 들은 순").forEach { (k, v) -> DropdownMenuItem({ Text(v) }, { vm.setSort(k); sortOpen = false }) } }
                }
        }
        if (ui.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
        ui.scanMessage?.let { Text(it, Modifier.padding(horizontal = 18.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall) }
        if (!ui.scanning && ui.tracks.isEmpty()) EmptyLibrary(vm::scan)
        else Box(Modifier.weight(1f)) {
            val listState = rememberLazyListState()
            LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 12.dp)) { items(ui.visibleTracks, key = { it.id }) { track ->
            MusicRow(
                track = track,
                selected = track.id in selectedIds,
                play = {
                    if (selectedIds.isEmpty()) {
                        vm.play(track, ui.visibleTracks)
                        if (ui.settings.openPlayerOnPlay) nav.navigate("player") { launchSingleTop = true }
                    } else toggleSelection(track)
                },
                select = { toggleSelection(track) },
                menu = { menuTrack = track },
                menuOnLeft = ui.settings.sort == "TITLE",
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .58f))
            } }
            if (ui.settings.sort == "TITLE") NameIndexRail(ui.visibleTracks, listState)
        }
    }
    menuTrack?.let { TrackMenu(it, vm, nav, requestDelete, selectedTracks.ifEmpty { ui.visibleTracks }, openAlbumPicker, afterPlay = { if (selectedTracks.isNotEmpty()) selectedIds = emptySet() }, close = { menuTrack = null }) }
    if (deleteSelectedConfirm) AlertDialog(onDismissRequest = { deleteSelectedConfirm = false }, title = { Text("선택한 ${selectedTracks.size}곡을 삭제할까요?") }, text = { Text("기기 음악 파일도 삭제됩니다.") }, confirmButton = { TextButton({ requestDeleteMany(selectedTracks); selectedIds = emptySet(); deleteSelectedConfirm = false }) { Text("삭제") } }, dismissButton = { TextButton({ deleteSelectedConfirm = false }) { Text("취소") } })
}

@Composable private fun BoxScope.NameIndexRail(tracks: List<TrackEntity>, state: androidx.compose.foundation.lazy.LazyListState) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val letters = listOf("#", "1", "ㄱ", "ㄴ", "ㄷ", "ㄹ", "ㅁ", "ㅂ", "ㅅ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ", "A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M", "N", "O", "P", "Q", "R", "S", "T", "U", "V", "W", "X", "Y", "Z", "🌐")
    var selected by remember { mutableStateOf<String?>(null) }
    var dragIndex by remember { mutableIntStateOf(-1) }
    fun jump(index: Int) {
        val safe = index.coerceIn(0, letters.lastIndex)
        if (safe == dragIndex) return
        dragIndex = safe
        selected = letters[safe]
        val target = if (letters[safe] == "1") "#" else letters[safe]
        val itemIndex = tracks.indexOfFirst { indexLabel(it.title) == target }
        if (itemIndex >= 0) scope.launch { state.scrollToItem(itemIndex) }
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }
    Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight(.84f).width(30.dp).padding(end = 2.dp)
        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .96f), RoundedCornerShape(15.dp))
        .pointerInput(letters) {
        // One fixed parent hit area converts every pointer Y coordinate directly to an index.
        // The navigator itself never scrolls; only the music LazyColumn does.
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            down.consume()
            fun indexAt(y: Float): Int = ((y.coerceIn(0f, size.height.toFloat()) / size.height.toFloat()) * letters.size).toInt().coerceIn(0, letters.lastIndex)
            jump(indexAt(down.position.y))
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                if (change.positionChanged()) { change.consume(); jump(indexAt(change.position.y)) }
            }
        }
    }
    ) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceEvenly, horizontalAlignment = Alignment.CenterHorizontally) {
            letters.forEachIndexed { index, letter -> Text(letter, color = if (index == dragIndex) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall) }
        }
    }
    selected?.let { Text(it, Modifier.align(Alignment.CenterEnd).offset(x = (-38).dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(16.dp)).padding(horizontal = 10.dp, vertical = 8.dp), style = MaterialTheme.typography.headlineSmall) }
}
private fun indexLabel(title: String): String { val c = title.trim().firstOrNull() ?: return "#"; return when { c.isDigit() || !c.isLetter() -> "#"; c in 'A'..'Z' || c in 'a'..'z' -> c.uppercaseChar().toString(); c in '가'..'깋' -> "ㄱ"; c in '나'..'닣' -> "ㄴ"; c in '다'..'딯' -> "ㄷ"; c in '라'..'맇' -> "ㄹ"; c in '마'..'밓' -> "ㅁ"; c in '바'..'빟' -> "ㅂ"; c in '사'..'앃' -> "ㅅ"; c in '아'..'잏' -> "ㅇ"; c in '자'..'짛' -> "ㅈ"; c in '차'..'칳' -> "ㅊ"; c in '카'..'킿' -> "ㅋ"; c in '타'..'팋' -> "ㅌ"; c in '파'..'핗' -> "ㅍ"; c in '하'..'힣' -> "ㅎ"; else -> "🌐" } }

private fun sortLabel(sort: String) = when(sort) { "RECENT" -> "최근 추가"; "PLAYED" -> "최근 들은 순"; "COUNT" -> "많이 들은 순"; else -> "이름 순" }

@Composable private fun EmptyLibrary(scan: () -> Unit) = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) { Icon(Icons.Default.GraphicEq, null, Modifier.size(64.dp), MaterialTheme.colorScheme.primary); Text("음악이 아직 없습니다", style = MaterialTheme.typography.titleLarge); Text("권한을 허용한 뒤 라이브러리를 검색하세요."); Button(scan) { Text("음악 검색") } }
}

internal fun sortFavoriteTracks(tracks: List<TrackEntity>, ascending: Boolean): List<TrackEntity> =
    if (ascending) tracks.sortedWith(compareBy<TrackEntity> { it.favoriteOrder ?: Int.MAX_VALUE }.thenBy { it.updatedAt })
    else tracks.sortedWith(compareByDescending<TrackEntity> { it.favoriteOrder ?: -1 }.thenByDescending { it.updatedAt })

@Composable private fun SpecialAlbumTracksScreen(name: String, tracks: List<TrackEntity>, favoriteAddedAscending: Boolean, viewModel: MainViewModel, nav: NavHostController, requestDelete: (TrackEntity) -> Unit, openPlayer: () -> Unit, openAlbumPicker: (List<TrackEntity>) -> Unit, back: () -> Unit) {
    var selectedIds by remember(name) { mutableStateOf<Set<String>>(emptySet()) }
    var menuTrack by remember(name) { mutableStateOf<TrackEntity?>(null) }
    val localTracks = remember(name) { mutableStateListOf<TrackEntity>() }
    var draggedId by remember(name) { mutableStateOf<String?>(null) }
    var dragY by remember(name) { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    LaunchedEffect(tracks.map { it.id to it.favoriteOrder }, draggedId) {
        if (draggedId == null && localTracks.map { it.id } != tracks.map { it.id }) {
            localTracks.clear(); localTracks.addAll(tracks)
        }
    }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(name) },
            navigationIcon = { IconButton(back) { Icon(Icons.Default.ArrowBack, "뒤로") } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent),
        )
        if (selectedIds.isNotEmpty()) AlbumTrackSelectionBar(
            count = selectedIds.size,
            play = { tracks.firstOrNull { it.id in selectedIds }?.let { viewModel.play(it, tracks.filter { track -> track.id in selectedIds }); openPlayer() }; selectedIds = emptySet() },
            append = { tracks.filter { it.id in selectedIds }.forEach(viewModel.player::append); selectedIds = emptySet() },
            addToAlbum = { openAlbumPicker(tracks.filter { it.id in selectedIds }) },
            remove = { if (name == "좋아요한 곡") tracks.filter { it.id in selectedIds }.forEach { viewModel.toggleFavorite(it.id) }; selectedIds = emptySet() },
            removeLabel = if (name == "좋아요한 곡") "좋아요 취소" else "목록에서 삭제",
        )
        if (tracks.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("아직 곡이 없습니다.") }
        } else {
            LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
                items(localTracks, key = { it.id }) { track ->
                    val dragModifier = if (name == "좋아요한 곡") Modifier.pointerInput(track.id, localTracks.size) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = { draggedId = track.id; dragY = 0f },
                            onDrag = { change, amount ->
                                change.consume(); dragY += amount.y
                                val from = localTracks.indexOfFirst { it.id == track.id }
                                if (from >= 0) {
                                    val rowPx = with(density) { 70.dp.toPx() }
                                    val offset = (dragY / rowPx).toInt()
                                    val target = (from + offset).coerceIn(localTracks.indices)
                                    if (target != from) {
                                        localTracks.add(target, localTracks.removeAt(from))
                                        dragY -= (target - from) * rowPx
                                    }
                                }
                            },
                            onDragCancel = { draggedId = null; dragY = 0f },
                            onDragEnd = {
                                val displayedOrder = localTracks.map { it.id }
                                viewModel.reorderFavorites(if (favoriteAddedAscending) displayedOrder else displayedOrder.asReversed())
                                draggedId = null; dragY = 0f
                            },
                        )
                    } else Modifier
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (name == "좋아요한 곡") Icon(
                            Icons.Default.DragHandle,
                            "길게 눌러 순서 변경",
                            Modifier.size(44.dp).padding(10.dp).then(dragModifier),
                        )
                        Box(Modifier.weight(1f)) {
                            MusicRow(track, track.id in selectedIds, { if (selectedIds.isEmpty()) { viewModel.play(track, localTracks); openPlayer() } else selectedIds = selectedIds.toggle(track.id) }, { selectedIds = selectedIds.toggle(track.id) }, { menuTrack = track })
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .58f))
                }
            }
        }
    }
    menuTrack?.let { track ->
        TrackMenu(track, viewModel, nav, requestDelete, localTracks, openAlbumPicker, afterPlay = {}, close = { menuTrack = null })
    }
}

@Composable private fun MusicRow(track: TrackEntity, selected: Boolean, play: () -> Unit, select: () -> Unit, menu: () -> Unit, menuOnLeft: Boolean = false) {
    val haptics = LocalHapticFeedback.current
    var titleOverflows by remember(track.id, track.title) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .52f) else Color.Transparent).pointerInput(track.id, selected) { detectTapGestures(onTap = { play() }, onLongPress = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); select() }) }.padding(horizontal = 16.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        if (selected) Icon(Icons.Default.CheckCircle, "선택됨", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 8.dp))
        if (menuOnLeft) IconButton(menu, Modifier.size(40.dp)) { Icon(Icons.Default.MoreVert, "곡 메뉴") }
        Artwork(track.displayArtworkUri().takeUnless { it.isNullOrBlank() }, 54)
        Column(Modifier.weight(1f).padding(start = 12.dp, end = 4.dp)) {
            Text(
                track.title,
                Modifier.fadeAtEnd(titleOverflows),
                maxLines = 1,
                overflow = TextOverflow.Clip,
                fontWeight = FontWeight.SemiBold,
                onTextLayout = { titleOverflows = it.hasVisualOverflow },
            )
            Text(track.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!menuOnLeft) IconButton(menu) { Icon(Icons.Default.MoreVert, "곡 메뉴") }
    }
}

@Composable private fun Artwork(uri: String?, size: Int, placeholderIconSize: Int = 20) {
    // MediaStore/legacy installs can return the app's old placeholder as an artwork URI.
    // Never render that bitmap as a real cover; use the canonical gray placeholder instead.
    val effectiveUri = uri?.takeUnless { it.contains("placeholder", ignoreCase = true) || it.contains("default_art", ignoreCase = true) || it.contains("ic_music", ignoreCase = true) }
    var imageFailed by remember(effectiveUri) { mutableStateOf(false) }
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF62626A)).border(1.dp, Color.Transparent, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
        if (effectiveUri != null && !imageFailed) AsyncImage(model = effectiveUri, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop, onError = { imageFailed = true })
        else Icon(Icons.Default.MusicNote, null, tint = Color.White, modifier = Modifier.size(placeholderIconSize.dp))
    }
}

/** Read-only CoreTextField keeps Android's native long-press and double-tap word selection. */
@Composable private fun DoubleTapSelectableText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = LocalContentColor.current,
) {
    var value by remember(text) { mutableStateOf(TextFieldValue(text)) }
    BasicTextField(
        value = value,
        onValueChange = { changed -> value = changed.copy(text = text) },
        modifier = modifier,
        readOnly = true,
        textStyle = style.copy(color = color),
        cursorBrush = SolidColor(Color.Transparent),
    )
}

@Composable private fun TrackDetailsDialog(track: TrackEntity, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("상세정보") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DoubleTapSelectableText(track.fileName, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold))
        DoubleTapSelectableText("크기: ${track.relativePath ?: track.uri}")
        DoubleTapSelectableText("길이: ${formatTime(track.durationMs)}")
        DoubleTapSelectableText("앨범: ${track.album}")
        DoubleTapSelectableText("아티스트: ${track.artist}")
        DoubleTapSelectableText("다운로드 날짜: ${SimpleDateFormat("yyyy년 M월 d일 HH:mm", Locale.getDefault()).format(Date(track.dateAdded))}")
        DoubleTapSelectableText("경로: ${track.relativePath ?: track.uri}", style = MaterialTheme.typography.bodySmall)
    } }, confirmButton = { TextButton(onClick = close) { Text("확인") } })
}

@Composable private fun TrackMenu(track: TrackEntity, vm: MainViewModel, nav: NavHostController, requestDelete: (TrackEntity) -> Unit, playQueue: List<TrackEntity>, openAlbumPicker: (List<TrackEntity>) -> Unit, afterPlay: () -> Unit, close: () -> Unit, removeFromAlbum: (() -> Unit)? = null) {
    val ui by vm.uiState.collectAsStateWithLifecycle()
    var deleteConfirm by remember { mutableStateOf(false) }
    var removeConfirm by remember { mutableStateOf(false) }
    ModalBottomSheet(close) { Column(Modifier.padding(bottom = 28.dp)) {
        ListItem(headlineContent = { Text(track.title, fontWeight = FontWeight.Bold) }, supportingContent = { Text(track.artist) }, leadingContent = { Artwork(track.displayArtworkUri(), 48) })
        MenuLine(Icons.Default.PlayArrow, "듣기") {
            vm.play(track, playQueue)
            afterPlay()
            close()
            if (ui.settings.openPlayerOnPlay) nav.navigate("player") { launchSingleTop = true }
        }
        MenuLine(Icons.Default.SkipNext, "다음 곡으로 재생") { vm.player.playNext(track); close() }
        MenuLine(Icons.Default.PlaylistAdd, "현재 재생목록에 추가") { vm.player.append(track); close() }
        MenuLine(Icons.Default.Album, "내 앨범에 추가") { openAlbumPicker(listOf(track)); close() }
        MenuLine(Icons.Default.Edit, "곡 정보 수정하기") { close(); nav.navigate("metadata/${track.id}") }
        MenuLine(Icons.Default.ContentCut, "음원 자르기") { close(); nav.navigate("trim/${track.id}") }
        MenuLine(Icons.Default.Lyrics, "가사 검색") { close(); nav.navigate("lyricsSearch/${track.id}") }
        MenuLine(Icons.Default.EditNote, "가사 직접 입력") { close(); vm.stageLyrics(null); nav.navigate("lyrics/${track.id}") }
        if (removeFromAlbum != null) MenuLine(Icons.Default.RemoveCircleOutline, "앨범에서 제외") { removeConfirm = true }
        MenuLine(Icons.Default.DeleteOutline, "삭제") { deleteConfirm = true }
    } }
    if (deleteConfirm) AlertDialog(
        onDismissRequest = { deleteConfirm = false }, title = { Text("이 음악 파일을 기기에서 삭제하시겠습니까?") },
        text = { Text("파일 자체가 삭제되며 다른 음악 앱에서도 사라질 수 있습니다.") },
        confirmButton = { TextButton({ deleteConfirm = false; close(); requestDelete(track) }) { Text("삭제", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ deleteConfirm = false }) { Text("취소") } },
    )
    if (removeConfirm) AlertDialog(
        onDismissRequest = { removeConfirm = false },
        title = { Text("앨범에서 곡을 제외할까요?") },
        text = { Text("앨범 내에서 해당 곡이 삭제됩니다.") },
        confirmButton = { TextButton({ removeConfirm = false; removeFromAlbum?.invoke(); close() }) { Text("제외") } },
        dismissButton = { TextButton({ removeConfirm = false }) { Text("취소") } },
    )
}

@Composable private fun MenuLine(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, click: () -> Unit) = ListItem({ Text(text) }, leadingContent = { Icon(icon, null) }, modifier = Modifier.clickable(onClick = click))

@Composable private fun LibrarySelectionBar(selection: LibrarySelectionUi) {
    Surface(color = Color.Transparent, modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp).purpleGlass(18)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            SelectionAction(Icons.Default.PlayArrow, "재생", selection.play)
            SelectionAction(Icons.Default.PlaylistAdd, "현재재생목록 추가", selection.append)
            SelectionAction(Icons.Default.Add, "내앨범 추가", selection.addToAlbum)
            SelectionAction(Icons.Default.DeleteOutline, "삭제", selection.delete, destructive = true)
        }
    }
}

@Composable private fun SelectionAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, click: () -> Unit, destructive: Boolean = false) {
    TextButton(onClick = click, contentPadding = PaddingValues(horizontal = 5.dp, vertical = 2.dp)) {
        Icon(icon, null, Modifier.size(16.dp), tint = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    }
}

/** Full-screen album selection: the user enters the same list context, not a dialog or sheet. */
@Composable private fun AlbumPickerScreen(
    albums: List<UserAlbumEntity>,
    vm: MainViewModel,
    tracks: List<TrackEntity>,
    back: () -> Unit,
    choose: (UserAlbumEntity) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("내 앨범에 추가${if (tracks.size > 1) " · ${tracks.size}곡" else ""}") },
            navigationIcon = { IconButton(back) { Icon(Icons.Default.ArrowBack, "뒤로") } },
            actions = { IconButton({ vm.createAlbum("새 앨범") }) { Icon(Icons.Default.Add, "새 앨범 추가") } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent),
        )
        if (albums.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("아직 내 앨범이 없습니다. 오른쪽 위에서 새 앨범을 추가하세요.") }
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(albums, key = { it.id }) { album ->
                val albumTracks by vm.observeAlbumTracks(album.id).collectAsStateWithLifecycle(emptyList())
                ListItem(
                    headlineContent = { Text(album.name) },
                    supportingContent = { Text("${albumTracks.size}곡") },
                    leadingContent = { AlbumArtworkThumbnail(album, vm, Modifier.size(54.dp)) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 70.dp).clickable { choose(album) },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
            }
        }
    }
}

@Composable private fun MetadataDialog(track: TrackEntity, vm: MainViewModel, close: () -> Unit) {
    var title by remember { mutableStateOf(track.title) }; var artist by remember { mutableStateOf(track.artist) }; var album by remember { mutableStateOf(track.album) }; var albumArtist by remember { mutableStateOf(track.albumArtist.orEmpty()) }; var message by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = close, title = { Text("곡 정보 수정") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { OutlinedTextField(title, { title = it }, label = { Text("곡 제목") }); OutlinedTextField(artist, { artist = it }, label = { Text("아티스트") }); OutlinedTextField(album, { album = it }, label = { Text("앨범") }); OutlinedTextField(albumArtist, { albumArtist = it }, label = { Text("앨범 아티스트") }); Text("Android의 Scoped Storage 승인 흐름을 사용하며, 공급자가 태그 쓰기를 막으면 저장되지 않습니다.", style = MaterialTheme.typography.bodySmall); message?.let { Text(it) } } }, confirmButton = { TextButton({ vm.updateMetadata(track, title, artist, album, albumArtist.ifBlank { null }) { message = it } }) { Text("저장") } }, dismissButton = { TextButton(close) { Text("취소") } })
}

@Composable private fun MiniPlayer(state: PlaybackState, open: () -> Unit, toggle: () -> Unit, next: () -> Unit) {
    val item = state.current ?: return
    Surface(color = Color.Transparent, modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp).purpleGlass(18).clickable(onClick = open)) { Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) { Artwork(item.mediaMetadata.artworkUri?.toString(), 46); Column(Modifier.weight(1f).padding(horizontal = 10.dp)) { Text(item.mediaMetadata.title?.toString().orEmpty(), Modifier.basicMarquee(), maxLines = 1, overflow = TextOverflow.Clip); Text(item.mediaMetadata.artist?.toString().orEmpty(), maxLines = 1, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }; FilledIconButton(toggle, Modifier.size(42.dp)) { Icon(if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, null) }; IconButton(next) { Icon(Icons.Default.SkipNext, null) } } }
}

@Composable private fun NowPlayingScreen(state: PlaybackState, vm: MainViewModel, nav: NavHostController, ui: MainUiState, openAlbumPicker: (List<TrackEntity>) -> Unit) {
    val tracks = ui.tracks
    val item = state.current
    val currentTrackId = item?.mediaMetadata?.extras?.getString("track_id")
    val track = tracks.find { it.id == currentTrackId }
    val currentLyrics by produceState<Pair<String, List<SyncedLyricLine>>>("" to emptyList(), currentTrackId) {
        if (currentTrackId != null) value = vm.lyrics(currentTrackId)
    }
    var moreOpen by remember { mutableStateOf(false) }
    var lyricsMode by remember { mutableStateOf(false) }
    var repeatOptions by remember { mutableStateOf(false) }
    var detailsOpen by remember { mutableStateOf(false) }
    var removeSyncConfirm by remember(currentTrackId) { mutableStateOf(false) }
    var syncRemovedLocally by remember(currentTrackId) { mutableStateOf(false) }
    var pendingLoopStart by remember(item?.mediaId) { mutableStateOf<Long?>(null) }
    val configuration = LocalConfiguration.current
    val fontScale = LocalDensity.current.fontScale
    val compactLandscape = configuration.screenWidthDp > configuration.screenHeightDp
    val previewOff = !ui.settings.coverLyricsPreview
    val sectionGap = if (compactLandscape) 10.dp else if (previewOff) 18.dp else 24.dp
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = if (compactLandscape) 12.dp else 22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(bottom = if (lyricsMode) sectionGap else 0.dp), verticalAlignment = Alignment.CenterVertically) { IconButton({ nav.popBackStack() }) { Icon(Icons.Default.KeyboardArrowDown, null) }; if (lyricsMode) { Row(Modifier.weight(1f).clickable { lyricsMode = false }, verticalAlignment = Alignment.CenterVertically) { Artwork(item?.mediaMetadata?.artworkUri?.toString(), 56); Column(Modifier.padding(start = 12.dp)) { Text(item?.mediaMetadata?.title?.toString().orEmpty(), Modifier.basicMarquee(), maxLines = 1, overflow = TextOverflow.Clip, fontWeight = FontWeight.Bold); Text(item?.mediaMetadata?.artist?.toString().orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1) } } } else Text("지금 재생 중", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium); Box { IconButton({ moreOpen = true }) { Icon(Icons.Default.MoreVert, "더보기") }; DropdownMenu(moreOpen, { moreOpen = false }) { val id = currentTrackId; DropdownMenuItem({ Text("상세 정보") }, { moreOpen = false; detailsOpen = true }); DropdownMenuItem({ Text("곡 정보·앨범 커버 변경") }, { moreOpen = false; id?.let { nav.navigate("metadata/$it") } }); DropdownMenuItem({ Text("음원 자르기") }, { moreOpen = false; id?.let { nav.navigate("trim/$it") } }); DropdownMenuItem({ Text("가사 검색") }, { moreOpen = false; id?.let { nav.navigate("lyricsSearch/$it") } }); DropdownMenuItem({ Text("가사 직접 입력/수정") }, { moreOpen = false; id?.let { nav.navigate("lyrics/$it") } }); DropdownMenuItem({ Text("가사 싱크 편집") }, { moreOpen = false; id?.let { nav.navigate("sync/$it") } }); if (currentLyrics.second.isNotEmpty() && !syncRemovedLocally) DropdownMenuItem({ Text("가사는 유지하고 싱크 제거") }, { moreOpen = false; removeSyncConfirm = true }) } } }
        if (detailsOpen && track != null) TrackDetailsDialog(track) { detailsOpen = false }
        if (removeSyncConfirm && currentTrackId != null) AlertDialog(
            onDismissRequest = { removeSyncConfirm = false },
            title = { Text("싱크를 제거할까요?") },
            text = { Text("가사 내용은 유지하고 시간 정보만 삭제합니다.") },
            confirmButton = { TextButton({ vm.removeLyricsSync(currentTrackId, currentLyrics.first) { syncRemovedLocally = true }; removeSyncConfirm = false }) { Text("싱크 제거") } },
            dismissButton = { TextButton({ removeSyncConfirm = false }) { Text("취소") } },
        )
        if (!lyricsMode) {
            Column(
                Modifier.weight(1f).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                // Keep every visual group on the same spacing rule. The bottom padding belongs
                // to the playback section, preventing title/artist from touching the seek bar
                // while still adapting naturally to available height and font scale.
                verticalArrangement = if (compactLandscape) Arrangement.Top else Arrangement.SpaceEvenly,
            ) {
                val coverSize = if (compactLandscape) 120 else if (ui.settings.coverLyricsPreview) 200 else 270
                val responsiveCover = when { fontScale >= 1.45f -> (coverSize * .66f).roundToInt(); fontScale >= 1.20f -> (coverSize * .78f).roundToInt(); else -> coverSize }
                Box(Modifier.clickable { lyricsMode = true }) { Artwork(item?.mediaMetadata?.artworkUri?.toString(), responsiveCover, (responsiveCover * .25f).roundToInt().coerceIn(46, 76)) }
                // Cover mode is intentionally cover → short lyrics → metadata. This keeps the
                // current lyric closest to the visual album while the title remains readable.
                if (ui.settings.coverLyricsPreview) {
                    track?.let { NowPlayingLyricsPanel(it.id, state.positionMs, vm, compact = compactLandscape, onClick = { lyricsMode = true }) }
                }
                Column(Modifier.fillMaxWidth().padding(bottom = if (compactLandscape) 6.dp else 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(item?.mediaMetadata?.title?.toString() ?: "재생 중인 곡 없음", Modifier.basicMarquee(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Clip)
                    Text(item?.mediaMetadata?.artist?.toString().orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else {
            track?.let { NowPlayingLyricsPanel(it.id, state.positionMs, vm, expanded = true, modifier = Modifier.weight(1f).fillMaxWidth(), onClick = { lyricsMode = false }) }
        }
        // The playback controls are outside the weighted content region, so they remain pinned
        // to the bottom even when no lyrics have been registered.
        Row { IconButton({ track?.let { vm.toggleFavorite(it.id) } }) { Icon(if(track?.isFavorite == true) Icons.Default.Favorite else Icons.Default.FavoriteBorder, "좋아요") }; IconButton({ track?.let { openAlbumPicker(listOf(it)) } }) { Icon(Icons.Default.Add, "내 앨범에 추가") }; IconButton({ nav.navigate("queue") }) { Icon(Icons.Default.QueueMusic, "현재 재생목록") } }
        Spacer(Modifier.height(if (compactLandscape) 4.dp else 6.dp)); Slider(
            value = state.positionMs.toFloat().coerceAtMost(state.durationMs.toFloat().coerceAtLeast(1f)),
            onValueChange = { vm.player.seekTo(it.roundToLong()) },
            valueRange = 0f..state.durationMs.toFloat().coerceAtLeast(1f),
            modifier = Modifier.height(20.dp),
            track = { sliderState -> SliderDefaults.Track(sliderState = sliderState, drawStopIndicator = null) },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(formatTime(state.positionMs)); Text(formatTime(state.durationMs)) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) {
            IconButton(vm.player::toggleShuffle) { Icon(Icons.Default.Shuffle, null, tint = if(state.shuffle) MaterialTheme.colorScheme.primary else LocalContentColor.current) }
            IconButton(vm.player::previous) { Icon(Icons.Default.SkipPrevious, null, Modifier.size(36.dp)) }
            FilledIconButton(vm.player::toggle, Modifier.size(70.dp)) { Icon(if(state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, null, Modifier.size(36.dp)) }
            IconButton(vm.player::next) { Icon(Icons.Default.SkipNext, null, Modifier.size(36.dp)) }
            IconButton({ repeatOptions = !repeatOptions }) { Icon(if(state.repeatMode == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat, "반복 설정", tint = if(state.repeatMode != 0) MaterialTheme.colorScheme.primary else LocalContentColor.current) }
        }
        val loop = state.loopRange
        if (repeatOptions) Surface(Modifier.fillMaxWidth().padding(top = 10.dp), color = if (loop != null) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (loop == null) "A-B 구간 반복" else "반복 A ${formatTime(loop.startMs)}  ·  B ${formatTime(loop.endMs)}", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(Player.REPEAT_MODE_OFF to "반복 안 함", Player.REPEAT_MODE_ONE to "한 곡 반복", Player.REPEAT_MODE_ALL to "전체 반복").forEach { (mode, label) ->
                        FilterChip(state.repeatMode == mode, { vm.player.setRepeatMode(mode) }, { Text(label) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton({ pendingLoopStart = state.positionMs }) { Text(if (pendingLoopStart == null) "시작 지점 설정" else "A ${formatTime(pendingLoopStart!!)}") }
                    Button({ pendingLoopStart?.let { vm.player.setLoop(it, state.positionMs); pendingLoopStart = null } }, enabled = pendingLoopStart != null) { Text("끝 지점 설정") }
                    if (loop != null) TextButton(vm.player::clearLoop) { Text("반복 해제") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(3_000L to "이전 3초", 5_000L to "이전 5초", 10_000L to "이전 10초").forEach { (duration, label) ->
                        TextButton({ vm.player.loopPrevious(duration) }) { Text(label) }
                    }
                }
            }
        }
    } }
}

@Composable private fun NowPlayingLyricsScreen(trackId: String, positionMs: Long, vm: MainViewModel, back: () -> Unit) {
    val lyrics by remember(trackId) { vm.observeLyrics(trackId) }
        .collectAsStateWithLifecycle(initialValue = "" to emptyList())
    Scaffold(topBar = { TopAppBar({ Text("가사") }, navigationIcon = { IconButton(back) { Icon(Icons.Default.ArrowBack, "뒤로") } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent)) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val activeRange = LrcCodec.activeRange(lyrics.second, positionMs)
            DoubleTapSelectableText(if (lyrics.first.isBlank()) "등록된 가사가 없습니다." else if (lyrics.second.isEmpty()) lyrics.first else lyrics.second.mapIndexed { index, line -> if (index in (activeRange ?: IntRange.EMPTY)) "♪ ${line.text}" else line.text }.joinToString("\n"), style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable private fun NowPlayingLyricsPanel(trackId: String, positionMs: Long, vm: MainViewModel, expanded: Boolean = false, compact: Boolean = false, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val lyrics by remember(trackId) { vm.observeLyrics(trackId) }
        .collectAsStateWithLifecycle(initialValue = "" to emptyList())
    val plain = lyrics.first
    val synced = lyrics.second
    if (plain.isBlank()) {
        Surface(modifier.fillMaxWidth().then(if (expanded) Modifier.fillMaxHeight() else Modifier.heightIn(min = if (compact) 60.dp else 80.dp, max = if (compact) 82.dp else 110.dp)).padding(top = 8.dp).purpleGlass(18).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier), color = Color.Transparent, shape = RoundedCornerShape(18.dp)) {
            Text("가사가 등록되지 않았습니다.", Modifier.padding(18.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val active = if (synced.isNotEmpty()) LrcCodec.activeIndex(synced, positionMs) else -1
    val activeRange = if (synced.isNotEmpty()) LrcCodec.activeRange(synced, positionMs) else null
    Surface(modifier.fillMaxWidth().then(if (expanded) Modifier.fillMaxHeight() else Modifier.heightIn(min = if (compact) 72.dp else 96.dp, max = if (compact) 108.dp else 150.dp)).purpleGlass(18).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier), color = Color.Transparent, shape = RoundedCornerShape(18.dp)) {
        if (!expanded && synced.isNotEmpty()) Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (active >= 0) {
                val stamp = synced[active].startTimeMs
                val block = synced.drop(active).takeWhile { it.startTimeMs == stamp }
                block.forEach { line -> Text(line.text, Modifier.fillMaxWidth().padding(bottom = 4.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
                synced.getOrNull(active + block.size)?.let { Text(it.text, Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge) }
            } else {
                synced.take(2).forEach { line -> Text(line.text, Modifier.fillMaxWidth().padding(bottom = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge) }
            }
        } else if (synced.isNotEmpty()) {
            val listState = rememberLazyListState()
            var userPinnedScroll by remember(trackId) { mutableStateOf(false) }
            var programmaticScroll by remember(trackId) { mutableStateOf(false) }
            // Entering lyrics mode starts in follow-playback mode. A direct user scroll opts out
            // until this panel is dismissed; returning from cover mode creates a fresh panel and
            // therefore resumes following the active lyric.
            val fontScale = LocalDensity.current.fontScale
            val precedingLines = when {
                fontScale >= 1.45f -> 0
                fontScale >= 1.20f -> 1
                else -> 3
            }
            LaunchedEffect(trackId, precedingLines) {
                programmaticScroll = true
                listState.scrollToItem((active - precedingLines).coerceAtLeast(0))
                programmaticScroll = false
            }
            LaunchedEffect(listState.isScrollInProgress) {
                if (listState.isScrollInProgress && !programmaticScroll) userPinnedScroll = true
            }
            LaunchedEffect(active, userPinnedScroll) {
                if (!userPinnedScroll && active >= 0) {
                    programmaticScroll = true
                    listState.animateScrollToItem((active - precedingLines).coerceAtLeast(0))
                    programmaticScroll = false
                }
            }
            LazyColumn(modifier = Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(start = 16.dp, top = if (fontScale >= 1.2f) 28.dp else 56.dp, end = 16.dp, bottom = 56.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                itemsIndexed(synced, key = { _, line -> line.id }) { index, line ->
                    val isActive = activeRange?.contains(index) == true
                    SelectionContainer { Text(line.text, Modifier.clickable { vm.player.seekTo(line.startTimeMs) }, color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, style = if (isActive) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge, fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal) }
                }
            }
        } else DoubleTapSelectableText(plain, Modifier.padding(16.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable private fun QueueScreen(state: PlaybackState, vm: MainViewModel, nav: NavHostController) {
    Column(Modifier.fillMaxSize()) { TopAppBar({ Text("현재 재생목록") }, navigationIcon = { IconButton({ nav.popBackStack() }) { Icon(Icons.Default.ArrowBack, null) } }, actions = { TextButton(vm.player::clear) { Text("비우기") } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent)); Text("현재 ${state.current?.let { state.queue.indexOf(it) + 1 } ?: 0} / ${state.queue.size}곡", Modifier.padding(16.dp)); LazyColumn { items(state.queue, key = { it.mediaId }) { item -> ListItem(headlineContent = { Text(item.mediaMetadata.title?.toString().orEmpty(), maxLines = 1) }, supportingContent = { Text(item.mediaMetadata.artist?.toString().orEmpty()) }, leadingContent = { Icon(Icons.Default.DragHandle, null) }, trailingContent = { Icon(Icons.Default.MoreVert, null) }) } } }
}

@Composable private fun AlbumsScreen(ui: com.hendo.hendomusic.MainUiState, vm: MainViewModel) {
    var createAlbum by remember { mutableStateOf(false) }; var createFolder by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) { TopAppBar({ Text("내 앨범", fontWeight = FontWeight.Bold) }, actions = { IconButton({ createFolder = true }) { Icon(Icons.Default.CreateNewFolder, null) }; IconButton({ createAlbum = true }) { Icon(Icons.Default.Add, null) } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent)); LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { item { SpecialAlbum("좋아요한 곡", ui.tracks.count { it.isFavorite }, Icons.Default.Favorite); SpecialAlbum("많이 들은 곡", ui.tracks.count { it.playCount > 0 }, Icons.Default.AutoGraph) }; items(ui.folders) { folder -> ListItem(headlineContent = { Text(folder.name) }, supportingContent = { Text("앨범 폴더") }, leadingContent = { Icon(Icons.Default.Folder, null) }) }; items(ui.albums) { album -> ListItem(headlineContent = { Text(album.name) }, supportingContent = { Text("사용자 앨범") }, leadingContent = { Icon(Icons.Default.Album, null) }, trailingContent = { Icon(Icons.Default.MoreVert, null) }, modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) } } }
    if(createAlbum) NameDialog("새 앨범") { it?.let(vm::createAlbum); createAlbum = false }
    if(createFolder) NameDialog("새 앨범 폴더") { it?.let(vm::createFolder); createFolder = false }
}

@Composable private fun SpecialAlbum(name: String, count: Int, icon: androidx.compose.ui.graphics.vector.ImageVector) = ListItem(headlineContent = { Text(name, fontWeight = FontWeight.SemiBold) }, supportingContent = { Text("${count}곡 · 자동 앨범") }, leadingContent = { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) })
@Composable private fun NameDialog(title: String, done: (String?) -> Unit) { var value by remember { mutableStateOf("") }; AlertDialog({ done(null) }, { TextButton({ if(value.isNotBlank()) done(value.trim()) }) { Text("만들기") } }, dismissButton = { TextButton({ done(null) }) { Text("취소") } }, title = { Text(title) }, text = { OutlinedTextField(value, { value = it }, singleLine = true) }) }

@Composable private fun SettingsScreen(ui: com.hendo.hendomusic.MainUiState, vm: MainViewModel, requestMedia: () -> Unit, requestOverlay: () -> Unit, chooseTree: () -> Unit, choosePlaylist: () -> Unit, exportPlaylist: (UserAlbumEntity) -> Unit, floatingChanged: (Boolean) -> Unit) {
    val context = LocalContext.current
    var exportSheet by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { TopAppBar({ Text("설정", fontWeight = FontWeight.Bold) }, colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent)); HeaderGradientDivider() }
        item { Section("라이브러리"); Choice("전체 음악 검색", ui.settings.scanMode == ScanMode.MEDIA_STORE) { vm.setScanMode(ScanMode.MEDIA_STORE) }; Choice("선택 폴더만 검색", ui.settings.scanMode == ScanMode.SELECTED_FOLDERS) { vm.setScanMode(ScanMode.SELECTED_FOLDERS) }; SettingLine(Icons.Default.FolderOpen, "음악 폴더 추가", "${ui.settings.treeUris.size}개 폴더 등록", chooseTree); SettingLine(Icons.Default.Refresh, "음악 라이브러리 다시 검색", ui.scanMessage.orEmpty(), vm::scan) }
        item { Section("플로팅 가사"); SwitchLine("다른 앱 위에 가사 표시", ui.settings.floatingLyrics) { if(it && !Settings.canDrawOverlays(context)) requestOverlay(); floatingChanged(it) }; Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) { Text("표시 줄 수", Modifier.weight(1f)); (1..3).forEach { FilterChip(it == ui.settings.floatingLines, { vm.setFloatingLines(it) }, { Text("${it}줄") }, Modifier.padding(start = 6.dp)) } } }
        item { Section("테마"); Row(Modifier.padding(horizontal = 16.dp)) { ThemeMode.entries.forEach { mode -> FilterChip(mode == ui.settings.theme, { vm.setTheme(mode) }, { Text(when(mode){ThemeMode.DARK->"다크";ThemeMode.LIGHT->"라이트";ThemeMode.SYSTEM->"시스템"}) }, Modifier.padding(4.dp)) } } }
        item {
            Section("최신 추가순 정렬")
            Choice("최신 곡 먼저", !ui.settings.recentSortAscending) { vm.setRecentSortAscending(false) }
            Choice("오래된 곡 먼저", ui.settings.recentSortAscending) { vm.setRecentSortAscending(true) }
        }
        item {
            Section("내 앨범 곡 추가순")
            Choice("최근 추가한 곡 먼저", !ui.settings.albumAddedAscending) { vm.setAlbumAddedAscending(false) }
            Choice("먼저 추가한 곡 먼저", ui.settings.albumAddedAscending) { vm.setAlbumAddedAscending(true) }
        }
        item {
            Section("좋아요 곡 추가순")
            Choice("최근 좋아요한 곡 먼저", !ui.settings.favoriteAddedAscending) { vm.setFavoriteAddedAscending(false) }
            Choice("먼저 좋아요한 곡 먼저", ui.settings.favoriteAddedAscending) { vm.setFavoriteAddedAscending(true) }
        }
        item { Section("재생"); SwitchLine("음악 재생 시 상세화면 자동 열기", ui.settings.openPlayerOnPlay, vm::setOpenPlayerOnPlay); SwitchLine("앨범커버 모드 가사 미리보기", ui.settings.coverLyricsPreview, vm::setCoverLyricsPreview); SwitchLine("많이 들은 곡 기록", ui.settings.trackListening, vm::setTrackListening) }
        item { Section("화면"); SwitchLine("앱을 보는 동안 화면 켜기", ui.settings.keepScreenOn, vm::setKeepScreenOn) }
        item {
            Section("Ambient Light")
            Text("재생 중인 앨범아트 색상으로 다른 앱 위에도 상단 조명을 표시합니다.", Modifier.padding(horizontal = 20.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            SwitchLine("Ambient Light", ui.settings.ambientLightEnabled) { enabled ->
                if (enabled && !Settings.canDrawOverlays(context)) requestOverlay()
                vm.setAmbientLightEnabled(enabled)
            }
        }
        item { Section("권한"); SettingLine(Icons.Default.AudioFile, "음악 및 알림 권한", if(hasAudioPermission(context)) "허용됨" else "권한 필요", requestMedia); SettingLine(Icons.Default.PictureInPicture, "다른 앱 위에 표시", if(Settings.canDrawOverlays(context)) "허용됨" else "권한 필요", requestOverlay) }
        item { Section("내 앨범 데이터"); SettingLine(Icons.Default.Sync, "삼성뮤직 공개 재생목록 동기화", "Android에서 공개한 재생목록을 내 앨범으로 가져옵니다", vm::importPublicPlaylists); SettingLine(Icons.Default.FileUpload, "내 앨범 가져오기", "Samsung SMPL / M3U / M3U8 / PLS 파일 선택", choosePlaylist); SettingLine(Icons.Default.FileDownload, "내 앨범 내보내기", "선택한 내 앨범을 M3U로 저장") { exportSheet = true } }
        item { Section("데이터"); SettingLine(Icons.Default.FileUpload, "LRC·앱 데이터 백업/복원", "가사 화면의 LRC 가져오기/내보내기와 Android 자동 백업 지원") {} }
    }
    if (exportSheet) AlertDialog(onDismissRequest = { exportSheet = false }, title = { Text("내보낼 앨범") }, text = { if (ui.albums.isEmpty()) Text("내보낼 사용자 앨범이 없습니다.") else LazyColumn(Modifier.heightIn(max = 360.dp)) { items(ui.albums, key = { it.id }) { album -> ListItem({ Text(album.name) }, modifier = Modifier.clickable { exportPlaylist(album); exportSheet = false }) } } }, confirmButton = { TextButton({ exportSheet = false }) { Text("닫기") } })
}

@Composable private fun Section(text: String) { Text(text, Modifier.padding(start = 20.dp, top = 22.dp, bottom = 6.dp), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold) }
@Composable private fun Choice(text: String, selected: Boolean, click: () -> Unit) = Row(Modifier.fillMaxWidth().clickable(onClick = click).padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) { RadioButton(selected, click); Text(text, Modifier.padding(start = 8.dp)) }
@Composable private fun SwitchLine(text: String, value: Boolean, changed: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) { Text(text, Modifier.weight(1f)); Switch(value, changed) }
@Composable private fun SettingLine(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, subtitle: String, click: () -> Unit) = ListItem(headlineContent = { Text(title) }, supportingContent = { if(subtitle.isNotBlank()) Text(subtitle) }, leadingContent = { Icon(icon, null) }, modifier = Modifier.clickable(onClick = click), colors = ListItemDefaults.colors(containerColor = Color.Transparent))

@Composable private fun LyricsEditor(trackId: String, vm: MainViewModel, nav: NavHostController) {
    var text by remember { mutableStateOf("") }; var synced by remember { mutableStateOf<List<SyncedLyricLine>>(emptyList()) }
    Column(Modifier.fillMaxSize()) { TopAppBar({ Text("가사 편집") }, navigationIcon = { IconButton({ nav.popBackStack() }) { Icon(Icons.Default.ArrowBack, null) } }, actions = { TextButton({ vm.saveLyrics(trackId, text, synced); nav.popBackStack() }) { Text("저장") } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent)); OutlinedTextField(text, { text = it }, placeholder = { Text("가사를 붙여넣거나 직접 입력하세요. 줄바꿈은 그대로 보존됩니다.") }, modifier = Modifier.fillMaxWidth().weight(1f).padding(16.dp)); Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { OutlinedButton({ synced = vm.importLrc(text) }) { Text("LRC 해석") }; Button({ nav.navigate("sync/$trackId") }, enabled = text.isNotBlank()) { Text("싱크 등록") } } }
}

@Composable private fun SyncEditor(trackId: String, playback: PlaybackState, vm: MainViewModel, nav: NavHostController) {
    var raw by remember { mutableStateOf("") }; val lines = remember(raw) { raw.lines().filter { it.isNotBlank() } }; var index by remember { mutableIntStateOf(0) }; var stamps by remember { mutableStateOf<Map<Int, Long>>(emptyMap()) }
    Column(Modifier.fillMaxSize().padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { IconButton({ nav.popBackStack() }) { Icon(Icons.Default.ArrowBack, null) }; Text("가사 싱크 등록", style = MaterialTheme.typography.titleLarge) }; Text("${formatTime(playback.positionMs)} / ${formatTime(playback.durationMs)}", color = MaterialTheme.colorScheme.primary); if(lines.isEmpty()) OutlinedTextField(raw, { raw = it }, label = { Text("줄 단위 가사") }, modifier = Modifier.fillMaxWidth().weight(1f)) else Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) { lines.getOrNull(index-1)?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }; Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.padding(vertical = 14.dp)) { Text(lines.getOrNull(index).orEmpty(), Modifier.padding(20.dp), style = MaterialTheme.typography.titleLarge) }; lines.getOrNull(index+1)?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) } }; Row { IconButton({ vm.player.seekTo((playback.positionMs-3000).coerceAtLeast(0)) }) { Icon(Icons.Default.Replay5, null) }; FilledIconButton(vm.player::toggle) { Icon(if(playback.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, null) }; IconButton({ vm.player.seekTo(playback.positionMs+3000) }) { Icon(Icons.Default.Forward5, null) } }; Row { OutlinedButton({ index = (index-1).coerceAtLeast(0) }) { Text("이전 줄") }; Button({ if(lines.isNotEmpty()) { stamps = stamps + (index to playback.positionMs); index = (index+1).coerceAtMost(lines.lastIndex) } }, Modifier.padding(horizontal = 8.dp)) { Text("현재 줄 싱크") }; OutlinedButton({ index = (index+1).coerceAtMost(lines.lastIndex.coerceAtLeast(0)) }) { Text("다음 줄") } }; Button({ val result = lines.mapIndexed { i, line -> SyncedLyricLine("$trackId:$i", stamps[i] ?: 0, line) }; vm.saveLyrics(trackId, lines.joinToString("\n"), result); nav.popBackStack() }, enabled = stamps.isNotEmpty(), modifier = Modifier.fillMaxWidth().padding(top = 14.dp)) { Text("싱크 가사 저장") } }
}

private fun formatTime(ms: Long): String { val sec = (ms / 1000).coerceAtLeast(0); return "%d:%02d".format(sec / 60, sec % 60) }
private fun hasAudioPermission(context: android.content.Context): Boolean { val p = if(Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE; return androidx.core.content.ContextCompat.checkSelfPermission(context, p) == android.content.pm.PackageManager.PERMISSION_GRANTED }
private fun hasNotificationPermission(context: android.content.Context): Boolean = Build.VERSION.SDK_INT < 33 || androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
