package com.nightcinder.c4mediaremote.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Network
import android.os.Bundle
import android.os.IBinder
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media.VolumeProviderCompat
import androidx.media.session.MediaButtonReceiver
import com.nightcinder.c4mediaremote.MainActivity
import com.nightcinder.c4mediaremote.R
import com.nightcinder.c4mediaremote.alarm.AlarmReporter
import com.nightcinder.c4mediaremote.data.Room
import com.nightcinder.c4mediaremote.data.SettingsRepository
import com.nightcinder.c4mediaremote.net.ControllerClient
import com.nightcinder.c4mediaremote.net.HomeGate
import com.nightcinder.c4mediaremote.net.HttpControllerClient
import com.nightcinder.c4mediaremote.net.StubControllerClient
import com.nightcinder.c4mediaremote.net.UnconfiguredControllerClient
import com.nightcinder.c4mediaremote.net.homeGate
import com.nightcinder.c4mediaremote.net.serverUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground media service exposing a MediaSession with a remote VolumeProvider.
 * Transport and custom actions call the Media Remote Bridge; status is polled to
 * drive the notification subtitle and the MediaSession metadata. It also owns the
 * [AlarmReporter], which sends the phone's next alarm to the wake light server.
 */
class MediaRemoteService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var settings: SettingsRepository
    private lateinit var roomLock: RoomLock
    private lateinit var session: MediaSessionCompat
    private lateinit var notificationManager: NotificationManager
    private lateinit var alarmReporter: AlarmReporter
    private lateinit var gate: HomeGate<Network>
    private lateinit var actions: CustomActionCoordinator

    @Volatile private var volumeLevel = 50
    @Volatile private var sourceName: String? = null
    /** Now-playing data from the bridge; npTitle null means no fresh data, so the room-based fallback is used. */
    @Volatile private var npTitle: String? = null
    @Volatile private var npArtist: String? = null
    @Volatile private var npApp: String? = null
    @Volatile private var powerOn: Boolean? = null
    @Volatile private var bridgeReportsVolume = false
    /** Volume ops queued or being sent; while non-zero, polled volume does not overwrite the local value. */
    private val pendingVolumeOps = AtomicInteger(0)
    /** Last known play state; drives the MediaSession PlaybackState so the UI offers the right button. */
    @Volatile private var playing = true
    /** ACTIVE/IDLE state, idle streak and connection error. Guarded by [notificationLock]. */
    private val card = MediaCardState(
        idlePollsBeforeHide = IDLE_POLLS_BEFORE_HIDE,
        failureHideAfterMs = FAILURE_HIDE_AFTER_MS,
    )
    /** Guards the card together with the notification posted for it, so a late refresh cannot repost the media card. */
    private val notificationLock = Any()
    /** Runs background calls and drops late results once the service is destroyed. */
    private val work = ServiceWork(scope, notificationLock)
    /** Keeps the card hidden after Stop while the wake light needs the service. Guarded by notificationLock. */
    private val stopHold = MediaStopHold(IDLE_POLLS_BEFORE_HIDE)
    /** Ends the wait between two status polls early. */
    private val pollNow = Channel<Unit>(Channel.CONFLATED)

    private val volumeOps = Channel<VolumeOp>(Channel.UNLIMITED)

    private val volumeProvider = object : VolumeProviderCompat(
        VolumeProviderCompat.VOLUME_CONTROL_ABSOLUTE,
        100,
        50,
    ) {
        override fun onAdjustVolume(direction: Int) {
            when {
                direction > 0 -> enqueueVolume(VolumeOp.Up)
                direction < 0 -> enqueueVolume(VolumeOp.Down)
            }
        }

        override fun onSetVolumeTo(volume: Int) {
            enqueueVolume(VolumeOp.Set(volume.coerceIn(0, 100)))
        }
    }

    private val sessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPlay() = transport("play", { it.play() }) { playing = true }
        override fun onPause() = transport("pause", { it.pause() }) { playing = false }
        override fun onSkipToNext() = dispatch("next") { it.next() }
        override fun onSkipToPrevious() = dispatch("prev") { it.prev() }

        override fun onCustomAction(action: String?, extras: Bundle?) {
            when (action) {
                ACTION_MUTE_TOGGLE -> actions.submit(CustomAction.MUTE_TOGGLE)
                ACTION_CYCLE_ROOM -> actions.submit(CustomAction.CYCLE_ROOM)
                ACTION_LOCK_ROOM -> toggleRoomLock()
                else -> Log.w(TAG, "Unknown custom action: $action")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        settings = SettingsRepository(this)
        roomLock = RoomLock(settings)
        actions = CustomActionCoordinator(
            scope = scope,
            client = ::buildClient,
            store = object : CustomActionStore {
                override suspend fun load() = settings.settings.first()
                override suspend fun setActiveRoom(room: Room) = settings.setActiveRoom(room)
            },
            onStateChanged = ::onActionStateChanged,
            onResult = ::report,
            log = { Log.i(TAG, it) },
        )
        notificationManager = getSystemService(NotificationManager::class.java)
        createChannels()
        session = MediaSessionCompat(this, "C4MediaRemote").apply {
            setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            setPlaybackState(buildPlaybackState())
            setPlaybackToRemote(volumeProvider)
            setCallback(sessionCallback)
            // Stays inactive (IDLE) until the first poll reports now-playing data.
            isActive = false
        }
        updateMetadata()
        work.launch { roomLock.observe { updatePlaybackState() } }
        gate = homeGate(this, settings::loadHomeNetwork)
        startVolumeWorker()
        startStatusPolling()
        alarmReporter = AlarmReporter(this, settings::loadAlarmConfig, gate::opener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) return onStopAction()
        if (intent?.action == ACTION_START_SESSION) {
            synchronized(notificationLock) { if (!work.isDestroyed()) stopHold.release() }
            pollNow.trySend(Unit)
        }
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON) {
            MediaButtonReceiver.handleIntent(session, intent)
        }
        // Always promote to foreground, including for media button intents, so the service never crashes.
        promoteToForeground()
        if (intent?.action == ACTION_ALARM_SETTINGS_CHANGED) {
            alarmReporter.onSettingsChanged()
            stopIfUnused(startId)
        }
        return START_STICKY
    }

    /**
     * Stop on the media card. It ends the service, unless the wake light is on: then only
     * the card goes away, and the idle notification and the alarm sender stay.
     */
    private fun onStopAction(): Int = synchronized(notificationLock) {
        if (work.isDestroyed()) return@synchronized START_NOT_STICKY
        when (stopHold.stop(wakeLightOn = alarmReporter.isOn)) {
            MediaStopHold.StopAction.STOP_SERVICE -> {
                stopSelf()
                START_NOT_STICKY
            }
            MediaStopHold.StopAction.HIDE_CARD -> {
                if (card.onStopHeld()) setMediaActive(false)
                START_STICKY
            }
        }
    }

    /** Stops the service when the wake light is off and there is no bridge token. */
    private fun stopIfUnused(startId: Int) {
        work.launch {
            val unused = work.catching {
                !settings.settings.first().alarmEnabled && settings.loadToken().isBlank()
            }.getOrDefault(false)
            // stopSelf(startId) does nothing if a newer start request has arrived meanwhile.
            if (unused && !work.isDestroyed()) stopSelf(startId)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        alarmReporter.close()
        work.destroy()
        synchronized(notificationLock) {
            session.isActive = false
            session.release()
        }
        super.onDestroy()
    }

    /** Runs one transport or room command in the background and reports the outcome. */
    private fun dispatch(name: String, block: suspend (ControllerClient) -> Result<Unit>) {
        work.launchCall(
            call = { block(buildClient()) },
            onResult = { result -> report(name, result) },
        )
    }

    /** Like [dispatch], but on success updates the play state and republishes the PlaybackState. */
    private fun transport(
        name: String,
        block: suspend (ControllerClient) -> Result<Unit>,
        onSuccess: () -> Unit,
    ) {
        work.launchCall(
            call = { block(buildClient()) },
            onResult = { result ->
                result.onSuccess {
                    onSuccess()
                    updatePlaybackState()
                }
                report(name, result)
            },
        )
    }

    private fun onActionStateChanged(state: ActionState) {
        if (work.isDestroyed()) return
        when (state) {
            ActionState.MUTE -> updatePlaybackState()
            ActionState.ROOM -> updateMetadata()
        }
    }

    /**
     * Lock room is a local, atomic DataStore edit, so it runs outside the coordinator's
     * FIFO worker and never waits behind a network mute or room command. [RoomLock.observe]
     * republishes the card with the new saved state.
     */
    private fun toggleRoomLock() {
        work.launch {
            work.catching { roomLock.toggle() }.onFailure { e ->
                Log.w(TAG, "lock_room failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun updatePlaybackState() {
        synchronized(notificationLock) {
            if (work.isDestroyed()) return
            session.setPlaybackState(buildPlaybackState())
            refreshNotification()
        }
    }

    /**
     * Volume requests are debounced: the worker sends at most one request every
     * MIN_VOLUME_INTERVAL_MS. When an absolute set is queued, earlier relative steps
     * are dropped (the set supersedes them) but the set itself and anything after it
     * are always sent, so the final value is never lost.
     */
    private fun startVolumeWorker() {
        work.launch {
            while (isActive) {
                val batch = mutableListOf(volumeOps.receive())
                while (true) {
                    val next = volumeOps.tryReceive().getOrNull() ?: break
                    batch += next
                }
                val lastSet = batch.indexOfLast { it is VolumeOp.Set }
                val toSend = if (lastSet >= 0) batch.subList(lastSet, batch.size) else batch
                try {
                    for (op in toSend) {
                        val name = when (op) {
                            VolumeOp.Up -> "volume_up"
                            VolumeOp.Down -> "volume_down"
                            is VolumeOp.Set -> "volume_set"
                        }
                        work.runCall(
                            call = {
                                when (op) {
                                    VolumeOp.Up -> buildClient().volumeUp()
                                    VolumeOp.Down -> buildClient().volumeDown()
                                    is VolumeOp.Set -> buildClient().volumeSet(op.level)
                                }
                            },
                            onResult = { result -> report(name, result) },
                        )
                        delay(MIN_VOLUME_INTERVAL_MS)
                    }
                } finally {
                    // Sent or superseded: these ops are no longer pending.
                    pendingVolumeOps.addAndGet(-batch.size)
                }
            }
        }
    }

    private fun enqueueVolume(op: VolumeOp) {
        // Optimistic local value so the system volume UI responds immediately.
        // The next status poll replaces it with the bridge's value.
        val step = if (bridgeReportsVolume) OPTIMISTIC_STEP else VOLUME_STEP_ESTIMATE
        val level = when (op) {
            VolumeOp.Up -> (volumeLevel + step).coerceIn(0, 100)
            VolumeOp.Down -> (volumeLevel - step).coerceIn(0, 100)
            is VolumeOp.Set -> op.level
        }
        volumeLevel = level
        volumeProvider.setCurrentVolume(level)
        pendingVolumeOps.incrementAndGet()
        volumeOps.trySend(op)
    }

    /**
     * Polls the bridge once on start and then every STATUS_POLL_INTERVAL_MS. Without a
     * bridge address and token, or away from the home network, there is no poll, only a
     * check for them every IDLE_POLL_INTERVAL_MS.
     */
    private fun startStatusPolling() {
        work.launch {
            while (isActive) {
                if (!hasBridge()) {
                    showNoBridge()
                    delay(IDLE_POLL_INTERVAL_MS)
                    continue
                }
                val alwaysOn = work.catching {
                    settings.settings.first().alwaysShowControls
                }.getOrDefault(false)
                val token = actions.pollToken()
                work.runCall(
                    call = { buildClient().status() },
                    onResult = { result ->
                        result.onSuccess { status ->
                            sourceName = status.source
                            npTitle = status.npTitle
                            npArtist = status.npArtist
                            npApp = status.npApp
                            powerOn = status.power
                            // These ignore polls that overlap or predate a local action on the same state.
                            actions.applyPolledMute(status.muted, token)
                            actions.applyPolledRoom(status.activeRoom, token)
                            // Bridge play state wins when reported; otherwise keep the locally tracked guess.
                            status.npPlaying?.let { playing = it }
                            bridgeReportsVolume = status.volume != null
                            status.volume?.let { reported ->
                                // Skip while our own volume ops are still queued or in flight,
                                // otherwise the poll would snap the slider back.
                                if (pendingVolumeOps.get() == 0) {
                                    volumeLevel = reported
                                    volumeProvider.setCurrentVolume(reported)
                                }
                            }
                            val hasNowPlaying = status.hasNowPlaying
                            synchronized(notificationLock) {
                                stopHold.onPoll(hasNowPlaying)
                                applyPollResult(hasNowPlaying = hasNowPlaying, alwaysOn = alwaysOn)
                            }
                            updateMetadata()
                        }.onFailure { e ->
                            val message = e.message ?: e.javaClass.simpleName
                            Log.w(TAG, "status poll failed: ${e.javaClass.simpleName}")
                            // A failed poll says nothing about playback: keep the idle streak and,
                            // for a bounded time, an active card. Before that limit Always show
                            // controls still activates the card unless Stop is holding it hidden;
                            // after it the card stays hidden until a successful poll or Stop/Start.
                            synchronized(notificationLock) {
                                if (work.isDestroyed()) return@onFailure
                                val changed = card.onPollFailure(
                                    message = message,
                                    alwaysOn = alwaysOn,
                                    stopHeld = stopHold.isHeld,
                                )
                                if (changed) setMediaActive(card.mediaActive)
                            }
                            // System media controls read their text from the session metadata,
                            // so refresh it with the error in the artist field.
                            updateMetadata()
                        }
                    },
                )
                if (work.isDestroyed()) return@launch
                refreshNotification()
                val interval = if (card.mediaActive) STATUS_POLL_INTERVAL_MS else IDLE_POLL_INTERVAL_MS
                withTimeoutOrNull(interval) { pollNow.receive() }
            }
        }
    }

    private suspend fun hasBridge(): Boolean = work.catching {
        settings.settings.first().hasAddress && settings.loadToken().isNotBlank() &&
            gate.opener() != null
    }.getOrDefault(false)

    /** No bridge to talk to: only the idle notification, and no connection error. */
    private fun showNoBridge() {
        synchronized(notificationLock) {
            if (work.isDestroyed()) return
            if (card.showNoBridge()) setMediaActive(false)
        }
    }

    /**
     * Applies one answered status poll to the ACTIVE/IDLE state. Switching to ACTIVE is
     * immediate; switching to IDLE happens only after IDLE_POLLS_BEFORE_HIDE consecutive
     * idle polls. Failed polls never call this (see [MediaCardState.onPollFailure]).
     */
    private fun applyPollResult(hasNowPlaying: Boolean, alwaysOn: Boolean) {
        synchronized(notificationLock) {
            if (work.isDestroyed()) return
            val changed = card.onPollSuccess(
                hasNowPlaying = hasNowPlaying,
                alwaysOn = alwaysOn,
                stopHeld = stopHold.isHeld,
            )
            if (changed) setMediaActive(card.mediaActive)
        }
    }

    private fun setMediaActive(active: Boolean) {
        synchronized(notificationLock) {
            if (work.isDestroyed()) return
            card.setActive(active)
            session.isActive = active
            Log.i(TAG, if (active) "state: ACTIVE" else "state: IDLE")
            try {
                promoteToForeground()
            } catch (e: Exception) {
                Log.w(TAG, "startForeground on state change failed: ${e.javaClass.simpleName}")
                refreshNotification()
            }
        }
    }

    /**
     * The media card and the idle notification use different ids. Moving the foreground service to
     * the other id makes Android remove the previous notification. With one shared id, Android drops
     * the idle update when the user has turned off the idle channel, and the media card stays up.
     */
    private fun promoteToForeground() {
        synchronized(notificationLock) {
            if (work.isDestroyed()) return
            ServiceCompat.startForeground(
                this,
                if (card.mediaActive) MEDIA_NOTIFICATION_ID else IDLE_NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        }
    }

    private fun report(name: String, result: Result<*>) {
        if (work.isDestroyed()) return
        result.onSuccess {
            synchronized(notificationLock) {
                if (!work.isDestroyed()) card.onCommandSuccess()
            }
        }.onFailure { e ->
            val message = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "$name failed: ${e.javaClass.simpleName}")
            synchronized(notificationLock) {
                if (!work.isDestroyed()) card.onCommandFailure(message)
            }
        }
        refreshNotification()
    }

    private suspend fun buildClient(): ControllerClient {
        val s = settings.settings.first()
        val token = settings.loadToken()
        if (!s.hasAddress) return UnconfiguredControllerClient()
        val baseUrl = serverUrl(s.address, s.port, s.pin)
        return if (USE_STUB_CONTROLLER) {
            StubControllerClient(baseUrl, token)
        } else {
            HttpControllerClient(baseUrl, token, gate::opener, s.pin)
        }
    }

    private fun subtitle(): String {
        card.errorSubtitle()?.let { return it }
        if (powerOn == false) return "Room off"
        if (actions.activeRoomName.isBlank()) return "Connected"
        val room = actions.activeRoomName
        val base = if (npTitle != null) {
            npApp?.let { "$room - $it" } ?: room
        } else {
            sourceName?.let { "Room: $room - $it" } ?: "Room: $room"
        }
        return roomLock.subtitle(base)
    }

    private fun updateMetadata() {
        synchronized(notificationLock) {
            if (work.isDestroyed()) return
            val title = npTitle
            val metadata = if (title != null) {
                MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                    .putString(
                        MediaMetadataCompat.METADATA_KEY_ARTIST,
                        card.metadataArtist(npArtist ?: npApp ?: sourceName ?: "Control4"),
                    )
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, actions.activeRoomName)
                    .build()
            } else {
                MediaMetadataCompat.Builder()
                    .putString(
                        MediaMetadataCompat.METADATA_KEY_TITLE,
                        actions.activeRoomName.ifBlank { "C4 Media Remote" },
                    )
                    .putString(
                        MediaMetadataCompat.METADATA_KEY_ARTIST,
                        card.metadataArtist(sourceName ?: "Control4"),
                    )
                    .build()
            }
            session.setMetadata(metadata)
            updatePlaybackState()
        }
    }

    /** Updates whichever notification is showing: the media card or the idle one with any error. */
    private fun refreshNotification() {
        synchronized(notificationLock) {
            if (work.isDestroyed()) return
            val id = if (card.mediaActive) MEDIA_NOTIFICATION_ID else IDLE_NOTIFICATION_ID
            notificationManager.notify(id, buildNotification())
        }
    }

    /**
     * Android SystemUI times out a paused media control after 10 minutes
     * (PAUSED_MEDIA_TIMEOUT): MediaDataProcessor.setInactive marks it inactive, hiding it
     * from the lock screen and collapsed quick settings. A resumption card from a
     * MediaBrowserService recent item lasts 2 days (RESUME_MEDIA_TIMEOUT) but is play-only
     * and only appears when the active notification is removed or its session is destroyed.
     * Keep reporting STATE_PAUSED truthfully while paused; reporting a playing state to
     * defeat the timeout would show the wrong control on the phone and watch.
     */
    private fun buildPlaybackState(): PlaybackStateCompat =
        PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS,
            )
            .addCustomAction(
                if (actions.muted) {
                    PlaybackStateCompat.CustomAction.Builder(
                        ACTION_MUTE_TOGGLE, "Unmute", android.R.drawable.ic_lock_silent_mode,
                    ).build()
                } else {
                    PlaybackStateCompat.CustomAction.Builder(
                        ACTION_MUTE_TOGGLE, "Mute", android.R.drawable.ic_lock_silent_mode_off,
                    ).build()
                },
            )
            .addCustomAction(
                PlaybackStateCompat.CustomAction.Builder(
                    ACTION_CYCLE_ROOM, "Cycle room", android.R.drawable.ic_menu_rotate,
                ).build(),
            )
            .addCustomAction(
                if (roomLock.locked) {
                    PlaybackStateCompat.CustomAction.Builder(
                        ACTION_LOCK_ROOM, roomLock.actionLabel, android.R.drawable.ic_lock_idle_lock,
                    ).build()
                } else {
                    PlaybackStateCompat.CustomAction.Builder(
                        ACTION_LOCK_ROOM, roomLock.actionLabel, R.drawable.ic_room_unlocked,
                    ).build()
                },
            )
            .setState(
                if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                0L,
                1f,
            )
            .build()

    private fun buildNotification(): Notification =
        if (card.mediaActive) buildMediaNotification() else buildIdleNotification()

    /** Minimal, silent, secret-visibility notification used while IDLE. Has no actions. */
    private fun buildIdleNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, IDLE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("C4 Media Remote")
            .setContentText(card.idleNotificationText())
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
    }

    private fun buildMediaNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, MediaRemoteService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val prev = mediaAction(
            android.R.drawable.ic_media_previous, "Previous", PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS,
        )
        val playPause = if (playing) {
            mediaAction(android.R.drawable.ic_media_pause, "Pause", PlaybackStateCompat.ACTION_PAUSE)
        } else {
            mediaAction(android.R.drawable.ic_media_play, "Play", PlaybackStateCompat.ACTION_PLAY)
        }
        val next = mediaAction(
            android.R.drawable.ic_media_next, "Next", PlaybackStateCompat.ACTION_SKIP_TO_NEXT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("C4 Media Remote")
            .setContentText(subtitle())
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2),
            )
            .addAction(prev)
            .addAction(playPause)
            .addAction(next)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop)
            .build()
    }

    private fun mediaAction(icon: Int, title: String, action: Long): NotificationCompat.Action =
        NotificationCompat.Action(
            icon,
            title,
            MediaButtonReceiver.buildMediaButtonPendingIntent(this, action),
        )

    private fun createChannels() {
        val channel = NotificationChannel(CHANNEL_ID, "Media remote", NotificationManager.IMPORTANCE_LOW).apply {
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        // Channel importance cannot change after creation, so IDLE gets its own channel.
        val idleChannel = NotificationChannel(IDLE_CHANNEL_ID, "Media remote idle", NotificationManager.IMPORTANCE_MIN).apply {
            lockscreenVisibility = Notification.VISIBILITY_SECRET
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
        notificationManager.createNotificationChannel(idleChannel)
    }

    private sealed interface VolumeOp {
        data object Up : VolumeOp
        data object Down : VolumeOp
        data class Set(val level: Int) : VolumeOp
    }

    companion object {
        private const val TAG = "MediaRemoteService"
        private const val CHANNEL_ID = "media_remote"
        private const val IDLE_CHANNEL_ID = "media_remote_idle"
        private const val MEDIA_NOTIFICATION_ID = 1
        private const val IDLE_NOTIFICATION_ID = 2

        const val ACTION_STOP = "com.nightcinder.c4mediaremote.action.STOP"
        const val ACTION_START_SESSION = "com.nightcinder.c4mediaremote.action.START_SESSION"
        const val ACTION_MUTE_TOGGLE = "mute_toggle"
        const val ACTION_CYCLE_ROOM = "cycle_room"
        const val ACTION_LOCK_ROOM = "lock_room"
        const val ACTION_ALARM_SETTINGS_CHANGED =
            "com.nightcinder.c4mediaremote.action.ALARM_SETTINGS_CHANGED"

        const val STATUS_POLL_INTERVAL_MS = 3_000L
        /** Poll interval while IDLE. */
        const val IDLE_POLL_INTERVAL_MS = 10_000L
        /** Consecutive idle polls required before switching from ACTIVE to IDLE. */
        const val IDLE_POLLS_BEFORE_HIDE = 3
        /** How long an active card is kept through failed polls before hiding. */
        const val FAILURE_HIDE_AFTER_MS = MediaCardState.DEFAULT_FAILURE_HIDE_AFTER_MS
        const val MIN_VOLUME_INTERVAL_MS = 200L
        /** Optimistic local nudge per volume key press while the bridge reports volume; corrected on the next poll. */
        const val OPTIMISTIC_STEP = 2
        /** Fallback local step, used only when status has no volume field. */
        const val VOLUME_STEP_ESTIMATE = 5

        /** Debug switch: route all calls to StubControllerClient (no network). Keep false for real use. */
        const val USE_STUB_CONTROLLER = false

        fun start(context: Context) {
            context.startForegroundService(Intent(context, MediaRemoteService::class.java))
        }

        /** Start media session: like [start], and brings back a card hidden by Stop. */
        fun startSession(context: Context) {
            context.startForegroundService(
                Intent(context, MediaRemoteService::class.java).setAction(ACTION_START_SESSION),
            )
        }

        /** Starts the service if needed and makes it read the wake light settings again. */
        fun alarmSettingsChanged(context: Context) {
            context.startForegroundService(
                Intent(context, MediaRemoteService::class.java).setAction(ACTION_ALARM_SETTINGS_CHANGED),
            )
        }
    }
}
