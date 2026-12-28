package com.nightcinder.c4mediaremote.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControllerStatusTest {

    private fun status(
        title: String? = null,
        app: String? = null,
        playing: Boolean? = null,
    ) = ControllerStatus(
        ok = true,
        version = "0.4.4",
        activeRoom = "Upstairs",
        nowPlaying = "",
        lockRoom = "",
        npTitle = title,
        npApp = app,
        npPlaying = playing,
    )

    @Test
    fun pausedTitleStillCountsAsNowPlaying() {
        assertTrue(status(title = "Show", playing = false).hasNowPlaying)
    }

    @Test
    fun pausedAppOnlyStillCountsAsNowPlaying() {
        assertTrue(status(app = "Plex", playing = false).hasNowPlaying)
    }

    @Test
    fun noNowPlayingFieldsIsNotNowPlaying() {
        assertFalse(status(playing = false).hasNowPlaying)
    }
}
