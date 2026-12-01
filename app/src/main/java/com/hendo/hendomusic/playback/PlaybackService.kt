package com.hendo.hendomusic.playback

import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.res.Configuration
import android.app.PendingIntent
import android.app.NotificationChannel
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.widget.RemoteViews
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import android.view.View
import android.provider.Settings
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaNotification
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionResult
import androidx.media3.exoplayer.source.ShuffleOrder
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.hendo.hendomusic.LuminaraApplication
import com.hendo.hendomusic.data.PlaybackQueueEntity
import com.hendo.hendomusic.data.PlaybackSessionEntity
import com.hendo.hendomusic.data.PlaybackHistoryEntity
import com.hendo.hendomusic.data.displayArtworkUri
import com.hendo.hendomusic.domain.LoopRange
import com.hendo.hendomusic.domain.LoopRangePolicy
import com.hendo.hendomusic.ambient.AmbientOverlayController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.Locale
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import kotlin.math.min

internal fun shouldPublishPlaybackNotification(
    playbackStarted: Boolean,
    closeRequested: Boolean,
    hasCurrentItem: Boolean,
): Boolean = playbackStarted && !closeRequested && hasCurrentItem

internal fun shouldShowPauseNotificationAction(
    playWhenReady: Boolean,
    playbackState: Int,
): Boolean = playWhenReady && playbackState != Player.STATE_IDLE && playbackState != Player.STATE_ENDED

@UnstableApi
class PlaybackService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private lateinit var notificationProvider: HendoNotificationProvider
    private lateinit var ambientOverlay: AmbientOverlayController
    private var ambientLightEnabled = false
    private var screenInteractive = true
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            screenInteractive = intent?.action != Intent.ACTION_SCREEN_OFF
            syncAmbientOverlay()
        }
    }
    private var closeRequested = false
    private var playbackStartedInService = false
    private var restoringSession = true
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val persistMutex = Mutex()
    private val dao by lazy { (application as LuminaraApplication).container.database.dao() }
    private val preferences by lazy { (application as LuminaraApplication).container.preferences }
    private val handler = Handler(Looper.getMainLooper())
    private val periodicSave = object : Runnable {
        override fun run() { scope.launch { persist() }; handler.postDelayed(this, 5_000) }
    }
    private var statsTrackId: String? = null
    private var listenedMs = 0L
    private var lastStatsTick = 0L
    private var countedCurrentPlay = false
    private val statsTicker = object : Runnable {
        override fun run() {
            if (::player.isInitialized) updatePlaybackStats()
            handler.postDelayed(this, 1_000)
        }
    }
    /** RemoteViews progress bars are snapshots. Refresh only while playing; player event
     * callbacks below perform immediate refreshes for pause, seek and track changes. */
    private val notificationProgressTicker = object : Runnable {
        override fun run() {
            if (::player.isInitialized && player.isPlaybackRequested() && canPublishPlaybackNotification()) {
                notificationProvider.refresh(session)
            }
            if (!closeRequested) handler.postDelayed(this, 1_000L)
        }
    }
    private var loopRange: LoopRange? = null
    private var loopTrackId: String? = null
    private var loopSeekPending = false
    private val loopTicker = object : Runnable {
        override fun run() {
            loopRange?.let { range ->
                if (player.isPlaying && player.currentMediaItem?.mediaMetadata?.extras?.getString(KEY_TRACK_ID) == loopTrackId && player.currentPosition >= range.endMs) { loopSeekPending = true; player.seekTo(range.startMs) }
            }
            handler.postDelayed(this, 40)
        }
    }

    override fun onCreate() {
        super.onCreate()
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        session = MediaSession.Builder(this, player).setCallback(sessionCallback).build()
        // Keep the HendoMusic RemoteViews player design. Unlike system MediaStyle, RemoteViews
        // progress is a snapshot, so notificationProgressTicker refreshes it only while playing.
        notificationProvider = HendoNotificationProvider(this)
        setMediaNotificationProvider(notificationProvider)
        ambientOverlay = AmbientOverlayController(
            this,
            (application as LuminaraApplication).container.ambientPaletteRepository,
            scope,
        )
        screenInteractive = getSystemService(PowerManager::class.java).isInteractive
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        player.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (loopSeekPending) { loopSeekPending = false; return }
                loopRange?.let { range -> if (newPosition.positionMs < range.startMs || newPosition.positionMs > range.endMs) clearLoop() }
            }
            override fun onEvents(player: Player, events: Player.Events) {
                if (player.playWhenReady && player.currentMediaItem != null) {
                    playbackStartedInService = true
                }
                if (closeRequested && player.playWhenReady && player.currentMediaItem != null) {
                    // A MediaController binding can keep this service instance alive after the
                    // explicit X action. A later play request must revive notification updates.
                    closeRequested = false
                    notificationProvider.resumeUpdates()
                    handler.removeCallbacks(notificationProgressTicker)
                    handler.post(notificationProgressTicker)
                }
                if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) { resetPlaybackStats(); clearLoop() }
                if (events.contains(Player.EVENT_REPEAT_MODE_CHANGED) && loopRange != null && player.repeatMode != Player.REPEAT_MODE_OFF) clearLoop()
                if (events.contains(Player.EVENT_REPEAT_MODE_CHANGED)) {
                    // Repeat is a player preference, not queue data. Persist it separately so
                    // it survives an empty queue, process death, and a later service rebuild.
                    scope.launch { preferences.setPlaybackRepeatMode(player.repeatMode) }
                }
                if (!restoringSession && events.containsAny(
                        Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED,
                        Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                        Player.EVENT_POSITION_DISCONTINUITY,
                    )) scope.launch { persist() }
                if (events.containsAny(
                        Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED,
                        Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_MEDIA_METADATA_CHANGED,
                    )) handler.post {
                    if (canPublishPlaybackNotification()) {
                        if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                            notificationProvider.refreshAfterTrackTransition(session)
                        } else {
                            notificationProvider.refresh(session)
                        }
                    }
                    else notificationProvider.cancelVisibleCard()
                }
                if (events.containsAny(
                        Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_MEDIA_METADATA_CHANGED,
                        Player.EVENT_TIMELINE_CHANGED,
                    )) syncAmbientOverlay()
            }
        })
        scope.launch {
            preferences.settings.map { it.ambientLightEnabled }.distinctUntilChanged().collect { enabled ->
                ambientLightEnabled = enabled
                syncAmbientOverlay()
            }
        }
        scope.launch {
            restore()
            restoringSession = false
            // Persist only after every restored player property, including shuffle, is in
            // place. setMediaItems emits intermediate events with ExoPlayer's default OFF.
            persist()
        }
        handler.post(periodicSave)
        handler.post(statsTicker)
        handler.post(notificationProgressTicker)
        handler.post(loopTicker)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (canPublishPlaybackNotification()) {
            // Let Media3 create/start the foreground notification once. After the provider is
            // initialized, publish through our coalesced path only. Calling super for every
            // player event lets older RemoteViews builds reach SystemUI after a track change
            // and intermittently overwrite the new song with the previous one.
            if (!notificationProvider.canRefresh()) {
                Log.d("HendoNotification", "framework update foreground=$startInForegroundRequired")
                super.onUpdateNotification(session, startInForegroundRequired)
            } else {
                // The first super call already promoted this service and we intentionally
                // keep the ongoing playback card alive until its X action is used. Calling
                // startForeground again here feeds another Media3 update back into this
                // method, flooding SystemUI and delaying a track change. Subsequent changes
                // therefore update the existing foreground notification exactly once.
                notificationProvider.refresh(session)
            }
        } else {
            notificationProvider.cancelVisibleCard()
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    private fun canPublishPlaybackNotification(): Boolean = shouldPublishPlaybackNotification(
        playbackStarted = playbackStartedInService,
        closeRequested = closeRequested,
        hasCurrentItem = ::player.isInitialized && player.currentMediaItem != null,
    )

    private fun Player.isPlaybackRequested(): Boolean = shouldShowPauseNotificationAction(
        playWhenReady = playWhenReady,
        playbackState = playbackState,
    )

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE_PLAYBACK) {
            closePlayback()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH_AMBIENT) {
            syncAmbientOverlay()
            return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun closePlayback() {
        if (closeRequested) return
        Log.d("PlaybackService", "Explicit notification close requested")
        closeRequested = true
        playbackStartedInService = false
        handler.removeCallbacks(notificationProgressTicker)
        notificationProvider.dismiss()
        ambientOverlay.hide()
        stopForeground(STOP_FOREGROUND_REMOVE)
        player.pause()
        player.stop()
        player.clearMediaItems()
        notificationProvider.dismiss()
        stopSelf()
    }

    private fun syncAmbientOverlay() {
        if (!::ambientOverlay.isInitialized) return
        val item = player.currentMediaItem
        if (ambientLightEnabled && screenInteractive && !closeRequested && player.isPlaying && item != null && Settings.canDrawOverlays(this)) {
            ambientOverlay.show(item.mediaMetadata.artworkUri?.toString())
        } else {
            ambientOverlay.hide()
        }
    }

    private val sessionCallback = object : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(SessionCommands.Builder().add(PLAY_NEXT_COMMAND).add(APPEND_COMMAND).add(TOGGLE_QUEUE_SHUFFLE_COMMAND).add(REORDER_QUEUE_COMMAND).add(SET_LOOP_COMMAND).add(CLEAR_LOOP_COMMAND).add(SessionCommand(COMMAND_STOP_PLAYBACK, android.os.Bundle.EMPTY)).add(SessionCommand(COMMAND_TOGGLE_FAVORITE, android.os.Bundle.EMPTY)).build())
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: android.os.Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                COMMAND_SET_LOOP -> {
                    val range = LoopRangePolicy.create(args.getLong(ARG_LOOP_START), args.getLong(ARG_LOOP_END))
                        ?: return Futures.immediateFuture(SessionResult(androidx.media3.session.SessionError.ERROR_BAD_VALUE))
                    enableLoop(range)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                COMMAND_CLEAR_LOOP -> { clearLoop(); return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS)) }
                COMMAND_TOGGLE_QUEUE_SHUFFLE -> {
                    toggleQueueShuffle()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                COMMAND_REORDER_QUEUE -> {
                    val requested = args.getStringArrayList(ARG_QUEUE_ORDER).orEmpty()
                    if (requested.size != player.mediaItemCount || requested.toSet().size != requested.size) {
                        return Futures.immediateFuture(SessionResult(androidx.media3.session.SessionError.ERROR_BAD_VALUE))
                    }
                    reorderQueue(requested)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                COMMAND_PLAY_NEXT, COMMAND_APPEND -> Unit
                COMMAND_TOGGLE_FAVORITE -> {
                    if (closeRequested) return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    player.currentMediaItem?.let { current -> current.mediaMetadata.extras?.getString(KEY_TRACK_ID)?.let { id ->
                        scope.launch { dao.toggleFavorite(id, System.currentTimeMillis()) }
                        val extras = android.os.Bundle(current.mediaMetadata.extras ?: android.os.Bundle()).apply {
                            putBoolean(KEY_FAVORITE, !getBoolean(KEY_FAVORITE, false))
                        }
                        player.replaceMediaItem(player.currentMediaItemIndex, current.buildUpon().setMediaMetadata(current.mediaMetadata.buildUpon().setExtras(extras).build()).build())
                        // A custom action does not always cause Samsung SystemUI to request a
                        // fresh RemoteViews bind. Force Media3 to rebuild the card now so the
                        // filled/outline heart changes in the already-open shade.
                        // The media item's extras are already updated synchronously above.
                        // Rebind now instead of posting behind Room/handler work so the heart
                        // responds as soon as the user taps it in the notification.
                        notificationProvider.refresh(session)
                    }}
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                COMMAND_STOP_PLAYBACK -> {
                    closePlayback()
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                else -> return Futures.immediateFuture(SessionResult(androidx.media3.session.SessionError.ERROR_NOT_SUPPORTED))
            }
            val itemBundle = args.getBundle(ARG_MEDIA_ITEM)
                ?: return Futures.immediateFuture(SessionResult(androidx.media3.session.SessionError.ERROR_BAD_VALUE))
            if (customCommand.customAction == COMMAND_APPEND) appendMediaItem(MediaItem.fromBundle(itemBundle))
            else insertPlayNext(MediaItem.fromBundle(itemBundle))
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    private fun enableLoop(range: LoopRange) {
        loopRange = range
        loopTrackId = player.currentMediaItem?.mediaMetadata?.extras?.getString(KEY_TRACK_ID)
        player.repeatMode = Player.REPEAT_MODE_OFF
        loopSeekPending = true
        player.seekTo(player.currentMediaItemIndex.coerceAtLeast(0), range.startMs)
        player.prepare()
        player.play()
    }
    private fun clearLoop() { loopRange = null; loopTrackId = null; loopSeekPending = false }

    private fun insertPlayNext(item: MediaItem) {
        val at = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
        if (!player.shuffleModeEnabled) { player.addMediaItem(at, item); return }
        if (player.mediaItemCount == 0) { player.addMediaItem(item); return }
        val timeline = player.currentTimeline
        val oldTraversal = buildList {
            var index = timeline.getFirstWindowIndex(true)
            while (index != C.INDEX_UNSET) {
                add(index)
                index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
            }
        }
        val shifted = oldTraversal.map { if (it >= at) it + 1 else it }.toMutableList()
        val shiftedCurrent = if (player.currentMediaItemIndex >= at) player.currentMediaItemIndex + 1 else player.currentMediaItemIndex
        val currentTraversalIndex = shifted.indexOf(shiftedCurrent).coerceAtLeast(0)
        shifted.add(currentTraversalIndex + 1, at)
        player.addMediaItem(at, item)
        player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(shifted.toIntArray(), System.nanoTime()))
    }

    /** Appending during shuffle joins the existing traversal at a fresh random later position. */
    private fun appendMediaItem(item: MediaItem) {
        if (!player.shuffleModeEnabled) { player.addMediaItem(item); return }
        if (player.mediaItemCount == 0) { player.addMediaItem(item); return }
        val timeline = player.currentTimeline
        val oldTraversal = buildList {
            var index = timeline.getFirstWindowIndex(true)
            while (index != C.INDEX_UNSET) {
                add(index)
                index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
            }
        }
        val addedIndex = player.mediaItemCount
        val current = player.currentMediaItemIndex.coerceAtLeast(0)
        val currentTraversal = oldTraversal.indexOf(current).coerceAtLeast(0)
        val insertion = (currentTraversal + 1..oldTraversal.size).random()
        player.addMediaItem(item)
        val order = oldTraversal.toMutableList().apply { add(insertion, addedIndex) }
        player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order.toIntArray(), System.nanoTime()))
    }

    /** Change Media3's shuffle traversal atomically; never loop thousands of main-thread moves. */
    private fun toggleQueueShuffle() {
        val current = player.currentMediaItem ?: run {
            player.shuffleModeEnabled = !player.shuffleModeEnabled
            scope.launch { persist() }
            return
        }
        val shuffled = !player.shuffleModeEnabled
        val currentIndex = player.currentMediaItemIndex.coerceAtLeast(0)
        val order = if (shuffled) {
            // Explicit current-first traversal guarantees Next starts with a random other song
            // while neither the current source nor the 2,000+ item timeline is replaced.
            val rest = (0 until player.mediaItemCount).filter { it != currentIndex }.shuffled()
            intArrayOf(currentIndex, *rest.toIntArray())
        } else {
            IntArray(player.mediaItemCount) { it }
        }
        player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order, System.nanoTime()))
        player.shuffleModeEnabled = shuffled
        scope.launch { persist() }
    }

    /** Applies one drag/drop transaction without rebuilding the playing MediaItem. */
    private fun reorderQueue(requested: List<String>) {
        val current = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        if (requested.toSet() != current.toSet()) return
        if (player.shuffleModeEnabled) {
            val positions = requested.map { mediaId -> current.indexOf(mediaId) }.toIntArray()
            player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(positions, System.nanoTime()))
            return
        }
        if (current == requested) return
        val firstMismatch = current.indices.firstOrNull { current[it] != requested[it] } ?: return
        fun moved(from: Int, to: Int): List<String> = current.toMutableList().apply { add(to, removeAt(from)) }
        val currentCandidate = current[firstMismatch]
        val currentDestination = requested.indexOf(currentCandidate)
        val desiredCandidate = requested[firstMismatch]
        val desiredSource = current.indexOf(desiredCandidate)
        when {
            currentDestination >= 0 && moved(firstMismatch, currentDestination) == requested ->
                player.moveMediaItem(firstMismatch, currentDestination)
            desiredSource >= 0 && moved(desiredSource, firstMismatch) == requested ->
                player.moveMediaItem(desiredSource, firstMismatch)
            else -> {
                // Defensive fallback for a future multi-item reorder: apply only the differing
                // positions while retaining the active MediaItem and its playback position.
                requested.forEachIndexed { target, id ->
                    val from = (0 until player.mediaItemCount).indexOfFirst { player.getMediaItemAt(it).mediaId == id }
                    if (from >= 0 && from != target) player.moveMediaItem(from, target)
                }
            }
        }
    }

    private suspend fun restore() = withContext(Dispatchers.IO) {
        val savedQueue = dao.queue()
        val savedSession = dao.session()
        val repeatMode = preferences.settings.first().playbackRepeatMode
        withContext(Dispatchers.Main) { player.repeatMode = repeatMode }
        if (savedQueue.isEmpty()) return@withContext
        val tracks = dao.tracks(savedQueue.map { it.trackId }).associateBy { it.id }
        val valid = savedQueue.mapNotNull { item -> tracks[item.trackId]?.toMediaItem(item.queueItemId) }
        if (valid.isEmpty()) return@withContext
        val wantedId = savedSession?.currentTrackId
        val savedIndex = savedSession?.currentIndex ?: 0
        val indexedTrackId = valid.getOrNull(savedIndex)?.mediaMetadata?.extras?.getString(KEY_TRACK_ID)
        val index = if (indexedTrackId == wantedId) savedIndex
        else valid.indexOfFirst { it.mediaMetadata.extras?.getString(KEY_TRACK_ID) == wantedId }.coerceAtLeast(0)
        withContext(Dispatchers.Main) {
            player.setMediaItems(valid, index, savedSession?.positionMs ?: 0)
            val shuffleEnabled = savedSession?.shuffleEnabled ?: false
            if (shuffleEnabled) {
                val savedOrder = savedSession?.shuffleOrder.orEmpty().split('|').filter { it.isNotBlank() }
                val positions = savedOrder.mapNotNull { id -> valid.indexOfFirst { it.mediaId == id }.takeIf { it >= 0 } }
                    .distinct().toMutableList()
                positions += valid.indices.filter { it !in positions }
                player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(positions.toIntArray(), System.nanoTime()))
            }
            player.shuffleModeEnabled = shuffleEnabled
            player.prepare()
            player.pause()
        }
    }

    private suspend fun persist() = persistMutex.withLock {
        if (!::player.isInitialized || restoringSession) return@withLock
        val items = (0 until player.mediaItemCount).map { index ->
            val item = player.getMediaItemAt(index)
            PlaybackQueueEntity(
                queueItemId = item.mediaId.ifBlank { UUID.randomUUID().toString() },
                trackId = item.mediaMetadata.extras?.getString(KEY_TRACK_ID) ?: item.mediaId,
                position = index,
                isPlayNext = item.mediaMetadata.extras?.getBoolean(KEY_PLAY_NEXT) ?: false,
            )
        }
        val currentTrackId = player.currentMediaItem?.mediaMetadata?.extras?.getString(KEY_TRACK_ID)
        val currentIndex = player.currentMediaItemIndex.coerceAtLeast(0)
        val positionMs = player.currentPosition.coerceAtLeast(0)
        val repeatMode = player.repeatMode
        val shuffleEnabled = player.shuffleModeEnabled
        val shuffleOrder = if (shuffleEnabled) {
            buildList {
                val timeline = player.currentTimeline
                var index = timeline.getFirstWindowIndex(true)
                while (index != C.INDEX_UNSET) {
                    add(player.getMediaItemAt(index).mediaId)
                    index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
                }
            }.joinToString("|")
        } else ""
        withContext(Dispatchers.IO) {
            dao.replaceQueue(items)
            dao.saveSession(
                PlaybackSessionEntity(
                    currentTrackId = currentTrackId, currentIndex = currentIndex,
                    positionMs = positionMs, repeatMode = repeatMode,
                    shuffleEnabled = shuffleEnabled,
                    shuffleOrder = shuffleOrder, updatedAt = System.currentTimeMillis(),
                )
            )
        }
    }

    private fun resetPlaybackStats() {
        statsTrackId = player.currentMediaItem?.mediaMetadata?.extras?.getString(KEY_TRACK_ID)
        listenedMs = 0
        countedCurrentPlay = false
        lastStatsTick = android.os.SystemClock.elapsedRealtime()
    }

    private fun updatePlaybackStats() {
        val currentId = player.currentMediaItem?.mediaMetadata?.extras?.getString(KEY_TRACK_ID)
        if (currentId != statsTrackId) resetPlaybackStats()
        val now = android.os.SystemClock.elapsedRealtime()
        if (player.isPlaying && currentId != null) listenedMs += (now - lastStatsTick).coerceIn(0, 2_000)
        lastStatsTick = now
        val duration = player.duration.takeIf { it > 0 } ?: 0
        if (!countedCurrentPlay && currentId != null && PlayCountPolicy.qualifies(listenedMs, duration)) {
            countedCurrentPlay = true
            scope.launch(Dispatchers.IO) {
                if (!(application as LuminaraApplication).container.preferences.settings.first().trackListening) return@launch
                val timestamp = System.currentTimeMillis()
                dao.countPlay(currentId, timestamp)
                dao.insertHistory(PlaybackHistoryEntity(trackId = currentId, playedAt = timestamp, listenedMs = listenedMs))
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) { scope.launch { persist() }; super.onTaskRemoved(rootIntent) }
    override fun onDestroy() {
        handler.removeCallbacks(periodicSave)
        handler.removeCallbacks(statsTicker)
        handler.removeCallbacks(notificationProgressTicker)
        handler.removeCallbacks(loopTicker)
        ambientOverlay.destroy()
        notificationProvider.release()
        runCatching { unregisterReceiver(screenReceiver) }
        runBlocking { persist() }
        session.release(); player.release(); scope.cancel(); super.onDestroy()
    }

    companion object {
        const val KEY_TRACK_ID = "track_id"
        const val KEY_FAVORITE = "favorite"
        const val KEY_PLAY_NEXT = "play_next"
        const val COMMAND_PLAY_NEXT = "com.hendo.hendomusic.PLAY_NEXT"
        const val COMMAND_APPEND = "com.hendo.hendomusic.APPEND"
        const val COMMAND_TOGGLE_QUEUE_SHUFFLE = "com.hendo.hendomusic.TOGGLE_QUEUE_SHUFFLE"
        const val COMMAND_REORDER_QUEUE = "com.hendo.hendomusic.REORDER_QUEUE"
        const val ARG_QUEUE_ORDER = "queue_order"
        const val ARG_MEDIA_ITEM = "media_item"
        const val COMMAND_SET_LOOP = "com.hendo.hendomusic.SET_LOOP"
        const val COMMAND_CLEAR_LOOP = "com.hendo.hendomusic.CLEAR_LOOP"
        const val COMMAND_STOP_PLAYBACK = "com.hendo.hendomusic.STOP_PLAYBACK"
        const val ACTION_CLOSE_PLAYBACK = "com.hendo.hendomusic.action.CLOSE_PLAYBACK"
        const val ACTION_REFRESH_AMBIENT = "com.hendo.hendomusic.action.REFRESH_AMBIENT"
        const val COMMAND_TOGGLE_FAVORITE = "com.hendo.hendomusic.TOGGLE_FAVORITE"
        const val ARG_LOOP_START = "loop_start"
        const val ARG_LOOP_END = "loop_end"
        val PLAY_NEXT_COMMAND = SessionCommand(COMMAND_PLAY_NEXT, android.os.Bundle.EMPTY)
        val APPEND_COMMAND = SessionCommand(COMMAND_APPEND, android.os.Bundle.EMPTY)
        val TOGGLE_QUEUE_SHUFFLE_COMMAND = SessionCommand(COMMAND_TOGGLE_QUEUE_SHUFFLE, android.os.Bundle.EMPTY)
        val REORDER_QUEUE_COMMAND = SessionCommand(COMMAND_REORDER_QUEUE, android.os.Bundle.EMPTY)
        val SET_LOOP_COMMAND = SessionCommand(COMMAND_SET_LOOP, android.os.Bundle.EMPTY)
        val CLEAR_LOOP_COMMAND = SessionCommand(COMMAND_CLEAR_LOOP, android.os.Bundle.EMPTY)
    }
}

@UnstableApi
private class HendoNotificationProvider(private val appContext: android.content.Context) : MediaNotification.Provider {
    private var lastMediaButtons: com.google.common.collect.ImmutableList<androidx.media3.session.CommandButton>? = null
    private var lastActionFactory: MediaNotification.ActionFactory? = null
    private var dismissed = false
    private var renderGeneration = 0L
    private var lastPublishElapsedRealtime = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val artworkScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val artworkRequests = mutableSetOf<String>()
    private val artworkCache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    init {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = appContext.getSystemService(NotificationManager::class.java)
            // A playback card should remain in the shade/status area without interrupting the
            // app every time a restored session posts its first notification.
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "HendoMusic 재생", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }
    }

    override fun createNotification(
        session: MediaSession,
        mediaButtons: com.google.common.collect.ImmutableList<androidx.media3.session.CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        callback: MediaNotification.Provider.Callback,
    ): MediaNotification {
        lastMediaButtons = mediaButtons
        lastActionFactory = actionFactory
        val player = session.player
        val showPauseAction = shouldShowPauseNotificationAction(player.playWhenReady, player.playbackState)
        val currentItem = player.currentMediaItem
        // Never fall back to Player.mediaMetadata here. During a transition it can still
        // describe the previous item and leave Samsung SystemUI showing the previous song.
        val metadata = currentItem?.mediaMetadata ?: MediaMetadata.EMPTY
        val launch = Intent(appContext, com.hendo.hendomusic.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(com.hendo.hendomusic.MainActivity.EXTRA_OPEN_PLAYER, true)
        }
        val contentIntent = PendingIntent.getActivity(appContext, 2001, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val previous = actionFactory.createMediaAction(session, IconCompat.createWithResource(appContext, android.R.drawable.ic_media_previous), "이전 곡", Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        val playPause = actionFactory.createMediaAction(session, IconCompat.createWithResource(appContext, if (showPauseAction) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play), if (showPauseAction) "일시정지" else "재생", Player.COMMAND_PLAY_PAUSE)
        val next = actionFactory.createMediaAction(session, IconCompat.createWithResource(appContext, android.R.drawable.ic_media_next), "다음 곡", Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        val favorite = actionFactory.createCustomAction(session, IconCompat.createWithResource(appContext, android.R.drawable.btn_star_big_on), "좋아요", PlaybackService.COMMAND_TOGGLE_FAVORITE, android.os.Bundle.EMPTY)
        val close = PendingIntent.getService(
            appContext,
            2002,
            Intent(appContext, PlaybackService::class.java).setAction(PlaybackService.ACTION_CLOSE_PLAYBACK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val duration = player.duration.takeIf { it > 0 } ?: 0L
        val favoriteOn = metadata.extras?.getBoolean(PlaybackService.KEY_FAVORITE, false) == true
        val artworkUri = metadata.artworkUri?.toString()
        val nightMode = appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val primaryColor = if (nightMode) Color.WHITE else Color.rgb(28, 28, 30)
        val secondaryColor = if (nightMode) Color.argb(220, 255, 255, 255) else Color.rgb(78, 78, 82)
        Log.d("HendoNotification", "render mediaId=${currentItem?.mediaId} title=${metadata.title} position=${player.currentPosition} duration=$duration requested=$showPauseAction playing=${player.isPlaying} favorite=$favoriteOn")
        val views = RemoteViews(appContext.packageName, com.hendo.hendomusic.R.layout.notification_hendo_player).apply {
            setTextViewText(com.hendo.hendomusic.R.id.notification_title, metadata.title ?: "HendoMusic")
            setTextViewText(com.hendo.hendomusic.R.id.notification_artist, metadata.artist ?: "알 수 없는 아티스트")
            setTextColor(com.hendo.hendomusic.R.id.notification_title, primaryColor)
            setTextColor(com.hendo.hendomusic.R.id.notification_artist, secondaryColor)
            setProgressBar(com.hendo.hendomusic.R.id.notification_progress, duration.coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), player.currentPosition.coerceIn(0L, duration).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), false)
            setTextViewText(com.hendo.hendomusic.R.id.notification_elapsed, formatNotificationTime(player.currentPosition))
            setTextViewText(com.hendo.hendomusic.R.id.notification_duration, formatNotificationTime(duration))
            setTextColor(com.hendo.hendomusic.R.id.notification_elapsed, secondaryColor)
            setTextColor(com.hendo.hendomusic.R.id.notification_duration, secondaryColor)
            setImageViewResource(com.hendo.hendomusic.R.id.notification_play_pause, if (showPauseAction) com.hendo.hendomusic.R.drawable.ic_notification_pause else com.hendo.hendomusic.R.drawable.ic_notification_play)
            setImageViewResource(com.hendo.hendomusic.R.id.notification_favorite, if (favoriteOn) com.hendo.hendomusic.R.drawable.ic_notification_heart else com.hendo.hendomusic.R.drawable.ic_notification_heart_outline)
            listOf(
                com.hendo.hendomusic.R.id.notification_previous,
                com.hendo.hendomusic.R.id.notification_play_pause,
                com.hendo.hendomusic.R.id.notification_next,
                com.hendo.hendomusic.R.id.notification_favorite,
                com.hendo.hendomusic.R.id.notification_close,
            ).forEach { setInt(it, "setColorFilter", primaryColor) }
            setOnClickPendingIntent(com.hendo.hendomusic.R.id.notification_previous, previous.actionIntent)
            setOnClickPendingIntent(com.hendo.hendomusic.R.id.notification_play_pause, playPause.actionIntent)
            setOnClickPendingIntent(com.hendo.hendomusic.R.id.notification_next, next.actionIntent)
            setOnClickPendingIntent(com.hendo.hendomusic.R.id.notification_favorite, favorite.actionIntent)
            setOnClickPendingIntent(com.hendo.hendomusic.R.id.notification_close, close)
        }
        bindArtwork(
            views = views,
            artworkViewId = com.hendo.hendomusic.R.id.notification_artwork,
            placeholderViewId = com.hendo.hendomusic.R.id.notification_artwork_placeholder,
            artworkUri = artworkUri,
            session = session,
        )
        val compactViews = RemoteViews(appContext.packageName, com.hendo.hendomusic.R.layout.notification_hendo_player_compact).apply {
            setTextViewText(com.hendo.hendomusic.R.id.notification_compact_title, metadata.title ?: "Music")
            setTextViewText(com.hendo.hendomusic.R.id.notification_compact_artist, metadata.artist ?: "알 수 없는 아티스트")
            setTextColor(com.hendo.hendomusic.R.id.notification_compact_title, primaryColor)
            setTextColor(com.hendo.hendomusic.R.id.notification_compact_artist, secondaryColor)
            setImageViewResource(com.hendo.hendomusic.R.id.notification_compact_play_pause, if (showPauseAction) com.hendo.hendomusic.R.drawable.ic_notification_pause else com.hendo.hendomusic.R.drawable.ic_notification_play)
            setInt(com.hendo.hendomusic.R.id.notification_compact_play_pause, "setColorFilter", primaryColor)
            setInt(com.hendo.hendomusic.R.id.notification_compact_next, "setColorFilter", primaryColor)
            setOnClickPendingIntent(com.hendo.hendomusic.R.id.notification_compact_play_pause, playPause.actionIntent)
            setOnClickPendingIntent(com.hendo.hendomusic.R.id.notification_compact_next, next.actionIntent)
        }
        bindArtwork(
            views = compactViews,
            artworkViewId = com.hendo.hendomusic.R.id.notification_compact_artwork,
            placeholderViewId = com.hendo.hendomusic.R.id.notification_compact_artwork_placeholder,
            artworkUri = artworkUri,
            session = session,
        )
        // The public version deliberately reuses the exact same compact/expanded RemoteViews.
        // Android or One UI may still collapse it on the lock screen, but no system MediaStyle
        // or full-screen artwork is introduced by the app.
        val publicNotification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(com.hendo.hendomusic.R.drawable.ic_notification_status)
            .setContentTitle(metadata.title ?: "HendoMusic")
            .setContentText(metadata.artist ?: "알 수 없는 아티스트")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCustomContentView(compactViews)
            .setCustomBigContentView(views)
            .build()
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            // Android requires a small icon, but this transparent glyph avoids a second
            // visible app icon in the custom player card.
            .setSmallIcon(com.hendo.hendomusic.R.drawable.ic_notification_status)
            .setContentTitle(metadata.title ?: "HendoMusic")
            .setContentText(metadata.artist ?: "알 수 없는 아티스트")
            .setContentIntent(contentIntent)
            // Clearing/swiping the card must not stop playback. Only the visible X action
            // above is wired to ACTION_CLOSE_PLAYBACK.
            // Playback notification remains pinned until the explicit close action is used.
            // This also prevents Android's generic clear-all from dropping an active session.
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPublicVersion(publicNotification)
            .setCustomContentView(compactViews)
            .setCustomBigContentView(views)
            .build()
        if (dismissed) {
            // Media3 can request one final render after the player is cleared. Cancel after
            // that framework post as well so a closed card cannot reappear.
            Handler(Looper.getMainLooper()).post {
                appContext.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            }
        }
        return MediaNotification(NOTIFICATION_ID, notification)
    }

    /** Ask Media3 to post the rebuilt RemoteViews so its foreground-notification state and
     * Samsung SystemUI stay synchronized with every progress snapshot. */
    fun canRefresh(): Boolean = lastMediaButtons != null && lastActionFactory != null

    fun refresh(session: MediaSession) {
        if (dismissed) return
        val expectedMediaId = session.player.currentMediaItem?.mediaId ?: return
        val generation = ++renderGeneration
        val publishDelayMs = (
            lastPublishElapsedRealtime + MIN_PUBLISH_INTERVAL_MS - SystemClock.elapsedRealtime()
        ).coerceAtLeast(0L)
        // Player transitions emit several events in one frame. Build only the newest request
        // and cap custom RemoteViews posts. Samsung queues rapid custom-notification updates;
        // without this cap an older song can remain visible while newer snapshots wait.
        mainHandler.postDelayed({
            if (!dismissed && generation == renderGeneration &&
                session.player.currentMediaItem?.mediaId == expectedMediaId
            ) {
                val buttons = lastMediaButtons ?: return@postDelayed
                val factory = lastActionFactory ?: return@postDelayed
                val rendered = createNotification(session, buttons, factory, NO_OP_CALLBACK)
                appContext.getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, rendered.notification)
                lastPublishElapsedRealtime = SystemClock.elapsedRealtime()
            }
        }, publishDelayMs)
    }

    /** ExoPlayer can publish transition and resolved-metadata events in separate main-loop
     * turns. Re-check the same current item after they settle, while rejecting stale items. */
    fun refreshAfterTrackTransition(session: MediaSession) {
        val expectedMediaId = session.player.currentMediaItem?.mediaId ?: return
        refresh(session)
        mainHandler.postDelayed({
            if (!dismissed && session.player.currentMediaItem?.mediaId == expectedMediaId) {
                refresh(session)
            }
        }, 180L)
    }

    fun resumeUpdates() {
        dismissed = false
    }

    fun cancelVisibleCard() {
        appContext.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    fun dismiss() {
        dismissed = true
        renderGeneration++
        lastMediaButtons = null
        lastActionFactory = null
        appContext.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    fun release() {
        artworkScope.cancel()
        artworkRequests.clear()
        artworkCache.evictAll()
    }

    override fun handleCustomCommand(session: MediaSession, action: String, extras: android.os.Bundle): Boolean = false

    private companion object {
        val NO_OP_CALLBACK = object : MediaNotification.Provider.Callback {
            override fun onNotificationChanged(mediaNotification: MediaNotification) = Unit
        }
        // Channel importance is immutable after creation, so use a new id to move existing
        // installs away from the previous heads-up/high-priority channel.
        // Samsung hides LOW-importance ongoing cards from its lock screen. This silent DEFAULT
        // channel is non-heads-up but remains eligible for the public lock-screen notification.
        const val CHANNEL_ID = "hendo_playback_public_v5"
        const val NOTIFICATION_ID = 1001
        const val MIN_PUBLISH_INTERVAL_MS = 250L
    }

    private fun formatNotificationTime(positionMs: Long): String {
        val seconds = (positionMs.coerceAtLeast(0L) / 1_000L)
        return String.format(Locale.getDefault(), "%d:%02d", seconds / 60, seconds % 60)
    }

    private fun bindArtwork(
        views: RemoteViews,
        artworkViewId: Int,
        placeholderViewId: Int,
        artworkUri: String?,
        session: MediaSession,
    ) {
        val key = artworkUri?.takeIf { it.isNotBlank() }
        val bitmap = key?.let(artworkCache::get)
        if (bitmap != null) {
            views.setImageViewBitmap(artworkViewId, bitmap)
            views.setViewVisibility(artworkViewId, View.VISIBLE)
            views.setViewVisibility(placeholderViewId, View.GONE)
            return
        }
        views.setViewVisibility(artworkViewId, View.GONE)
        views.setViewVisibility(placeholderViewId, View.VISIBLE)
        if (key != null) requestArtwork(key, session)
    }

    private fun requestArtwork(key: String, session: MediaSession) {
        if (!artworkRequests.add(key)) return
        artworkScope.launch {
            val bitmap = withContext(Dispatchers.IO) { decodeNotificationArtwork(key) }
            artworkRequests.remove(key)
            if (bitmap != null) artworkCache.put(key, bitmap)
            if (!dismissed && session.player.currentMediaItem?.mediaMetadata?.artworkUri?.toString() == key) {
                refresh(session)
            }
        }
    }

    private fun decodeNotificationArtwork(value: String): Bitmap? = runCatching {
        val uri = Uri.parse(value)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openArtwork(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 384 || bounds.outHeight / sample > 384) sample *= 2
        val decoded = openArtwork(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            })
        } ?: return null
        val side = min(decoded.width, decoded.height)
        val square = Bitmap.createBitmap(decoded, (decoded.width - side) / 2, (decoded.height - side) / 2, side, side)
        val scaled = Bitmap.createScaledBitmap(square, 192, 192, true)
        if (square !== decoded && square !== scaled) square.recycle()
        if (decoded !== square && decoded !== scaled) decoded.recycle()
        scaled
    }.getOrNull()

    private fun openArtwork(uri: Uri): InputStream? = when (uri.scheme) {
        "file" -> uri.path?.let(::File)?.takeIf(File::exists)?.let(::FileInputStream)
        else -> appContext.contentResolver.openInputStream(uri)
    }
}

private fun com.hendo.hendomusic.data.TrackEntity.toMediaItem(instanceId: String = UUID.randomUUID().toString()): MediaItem {
    val extras = android.os.Bundle().apply { putString(PlaybackService.KEY_TRACK_ID, id); putBoolean(PlaybackService.KEY_FAVORITE, isFavorite) }
    return MediaItem.Builder().setMediaId(instanceId).setUri(uri.toUri()).setMediaMetadata(
        MediaMetadata.Builder().setTitle(title).setArtist(artist).setAlbumTitle(album)
            .setArtworkUri(displayArtworkUri()?.toUri()).setExtras(extras).build()
    ).build()
}

fun com.hendo.hendomusic.data.TrackEntity.asMediaItem() = toMediaItem()
