package com.nightcinder.c4mediaremote.service

/**
 * ACTIVE/IDLE state of the media card and the last connection error. Not thread safe;
 * the caller synchronizes (MediaRemoteService uses notificationLock).
 *
 * Only an answered status poll changes [mediaActive] and [idleStreak]. A failed poll
 * says nothing about playback: it records [connectionError] and leaves the idle streak
 * unchanged. An active card is kept through failures only for a bounded time, because
 * it takes over the phone's volume keys. After that bound, the card stays hidden
 * through further failures - even with always-show-controls on - until a successful
 * poll (or Stop/Start) resets the failure run. Before the bound, always-show-controls
 * still activates the card on a failed poll unless Stop is holding it hidden.
 */
class MediaCardState(
    private val idlePollsBeforeHide: Int,
    private val failureHideAfterMs: Long = DEFAULT_FAILURE_HIDE_AFTER_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {

    /** true = ACTIVE (media card shown); false = IDLE (minimal notification, session hidden). Starts IDLE. */
    @Volatile
    var mediaActive = false
        private set

    /** Consecutive answered status polls without now-playing data (debounce for the switch to IDLE). */
    var idleStreak = 0
        private set

    /** Last connection or certificate error shown on the card; null after a successful call. */
    @Volatile
    var connectionError: String? = null
        private set

    /** Clock reading when the current run of failed status polls began; null after a success. */
    private var failureSinceMs: Long? = null

    /** True after the failure bound expired; further failures stay hidden until a success resets it. */
    private var hiddenByFailure = false

    /**
     * Applies one answered status poll. Switching to ACTIVE is immediate; switching to
     * IDLE happens only after [idlePollsBeforeHide] idle polls in a row. Returns true
     * when [mediaActive] changed.
     */
    fun onPollSuccess(hasNowPlaying: Boolean, alwaysOn: Boolean, stopHeld: Boolean): Boolean {
        connectionError = null
        failureSinceMs = null
        hiddenByFailure = false
        val wantActive = if (stopHeld) {
            false
        } else if (alwaysOn || hasNowPlaying) {
            idleStreak = 0
            true
        } else {
            idleStreak++
            mediaActive && idleStreak < idlePollsBeforeHide
        }
        return setActive(wantActive)
    }

    /**
     * Records a failed status poll. Playback and the idle streak are unchanged: a failure
     * is not an idle poll. Before the [failureHideAfterMs] bound, [alwaysOn] activates or
     * keeps the card shown unless [stopHeld] holds it hidden. Once the current run of
     * failures reaches the bound, the card hides and stays hidden through further failures
     * (even with [alwaysOn]) until a successful poll or Stop/Start resets the run, so a
     * failed bridge does not flicker the card back on every poll. Returns true when
     * [mediaActive] changed.
     */
    fun onPollFailure(
        message: String,
        alwaysOn: Boolean = false,
        stopHeld: Boolean = false,
    ): Boolean {
        connectionError = message
        val now = clock()
        val started = failureSinceMs ?: now.also { failureSinceMs = it }
        if (now - started >= failureHideAfterMs) hiddenByFailure = true
        val wantActive = when {
            stopHeld -> false
            hiddenByFailure -> false
            alwaysOn -> true
            !mediaActive -> false
            else -> true
        }
        return setActive(wantActive)
    }

    /** A command (not a status poll) succeeded; the failure poll run is unchanged. */
    fun onCommandSuccess() {
        connectionError = null
    }

    /** A command (not a status poll) failed. */
    fun onCommandFailure(message: String) {
        connectionError = message
    }

    /**
     * No bridge configured, or away from the home network: IDLE, no error, streak reset.
     * Returns true when [mediaActive] changed.
     */
    fun showNoBridge(): Boolean {
        connectionError = null
        failureSinceMs = null
        hiddenByFailure = false
        idleStreak = 0
        return setActive(false)
    }

    /**
     * Stop hid the card while the service keeps running: reset the streak.
     * Returns true when [mediaActive] changed.
     */
    fun onStopHeld(): Boolean {
        failureSinceMs = null
        hiddenByFailure = false
        idleStreak = 0
        return setActive(false)
    }

    /** Applies a direct ACTIVE/IDLE change. Returns true when [mediaActive] changed. */
    fun setActive(active: Boolean): Boolean {
        if (active == mediaActive) return false
        mediaActive = active
        return true
    }

    /** Error line shown as the card subtitle; null when there is no connection error. */
    fun errorSubtitle(): String? = connectionError?.let { "Controller unreachable: $it" }

    /** Text of the minimal idle notification: the error when there is one, otherwise idle. */
    fun idleNotificationText(): String = errorSubtitle() ?: IDLE_TEXT

    /**
     * Artist for the MediaSession metadata. Android 11+ system media controls take their
     * text from the session metadata, so the error must be copied here as well.
     */
    fun metadataArtist(fallback: String): String = errorSubtitle() ?: fallback

    companion object {
        /** Consecutive failed polls stay on the active card for about one minute. */
        const val DEFAULT_FAILURE_HIDE_AFTER_MS = 60_000L
        const val IDLE_TEXT = "Idle - nothing playing"
    }
}
