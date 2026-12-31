package com.nightcinder.c4mediaremote.service

/**
 * ACTIVE/IDLE state of the media card and the last connection error. Not thread safe;
 * the caller synchronizes (MediaRemoteService uses notificationLock).
 *
 * Only an answered status poll changes [mediaActive] and [idleStreak]. A failed poll
 * says nothing about playback: it records [connectionError] and leaves both unchanged,
 * so an active card stays up and can show the error.
 */
class MediaCardState(private val idlePollsBeforeHide: Int) {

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

    /**
     * Applies one answered status poll. Switching to ACTIVE is immediate; switching to
     * IDLE happens only after [idlePollsBeforeHide] idle polls in a row. Returns true
     * when [mediaActive] changed.
     */
    fun onPollSuccess(hasNowPlaying: Boolean, alwaysOn: Boolean, stopHeld: Boolean): Boolean {
        connectionError = null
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
     * Records a failed status poll. Playback and the card state are unchanged: a failure
     * is not an idle poll, and the error stays visible on the card.
     */
    fun onPollFailure(message: String) {
        connectionError = message
    }

    /** A command (not a status poll) succeeded. */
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
        idleStreak = 0
        return setActive(false)
    }

    /**
     * Stop hid the card while the service keeps running: reset the streak.
     * Returns true when [mediaActive] changed.
     */
    fun onStopHeld(): Boolean {
        idleStreak = 0
        return setActive(false)
    }

    /** Applies a direct ACTIVE/IDLE change. Returns true when [mediaActive] changed. */
    fun setActive(active: Boolean): Boolean {
        if (active == mediaActive) return false
        mediaActive = active
        return true
    }
}
