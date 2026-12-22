package com.nightcinder.c4mediaremote.service

/**
 * What Stop on the media card does, and how long the card then stays hidden while the
 * service keeps running for the wake light. Not thread safe; the caller synchronizes.
 *
 * The card stays hidden until the bridge has reported nothing playing for
 * [idlePollsNeeded] polls in a row and then reports playback again. A failed poll says
 * nothing about playback, so it does not count: a short loss of the bridge must not bring
 * the card back over the item that was stopped.
 */
class MediaStopHold(private val idlePollsNeeded: Int) {

    enum class StopAction { STOP_SERVICE, HIDE_CARD }

    /** True while the card must stay hidden. */
    var isHeld = false
        private set
    private var idlePolls = 0

    /** Stop was pressed. */
    fun stop(wakeLightOn: Boolean): StopAction {
        if (!wakeLightOn) return StopAction.STOP_SERVICE
        isHeld = true
        idlePolls = 0
        return StopAction.HIDE_CARD
    }

    /** Start media session was tapped. */
    fun release() {
        isHeld = false
    }

    /** Records one answered status poll. */
    fun onPoll(hasNowPlaying: Boolean) {
        if (!isHeld) return
        if (!hasNowPlaying) {
            idlePolls++
        } else if (idlePolls >= idlePollsNeeded) {
            release()
        } else {
            idlePolls = 0
        }
    }
}
