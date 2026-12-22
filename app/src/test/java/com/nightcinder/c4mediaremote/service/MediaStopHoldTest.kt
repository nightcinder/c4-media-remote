package com.nightcinder.c4mediaremote.service

import com.nightcinder.c4mediaremote.service.MediaStopHold.StopAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaStopHoldTest {

    private val hold = MediaStopHold(idlePollsNeeded = 3)

    private fun polls(vararg hasNowPlaying: Boolean) = hasNowPlaying.forEach(hold::onPoll)

    @Test
    fun withTheWakeLightOffStopEndsTheService() {
        assertEquals(StopAction.STOP_SERVICE, hold.stop(wakeLightOn = false))
        assertFalse(hold.isHeld)
    }

    @Test
    fun withTheWakeLightOnStopOnlyHidesTheCard() {
        assertEquals(StopAction.HIDE_CARD, hold.stop(wakeLightOn = true))
        assertTrue(hold.isHeld)
    }

    @Test
    fun theStoppedItemDoesNotBringTheCardBack() {
        hold.stop(wakeLightOn = true)
        polls(true, true, true, true, true)
        assertTrue(hold.isHeld)
    }

    @Test
    fun aShortGapBetweenItemsIsNotAnIdlePeriod() {
        hold.stop(wakeLightOn = true)
        polls(false, false, true, false, false, true)
        assertTrue(hold.isHeld)
    }

    @Test
    fun playbackAfterAnIdlePeriodBringsTheCardBack() {
        hold.stop(wakeLightOn = true)
        polls(true, false, false, false, false)
        assertTrue("nothing playing yet", hold.isHeld)
        polls(true)
        assertFalse(hold.isHeld)
    }

    @Test
    fun startMediaSessionBringsTheCardBack() {
        hold.stop(wakeLightOn = true)
        hold.release()
        assertFalse(hold.isHeld)
    }

    @Test
    fun aSecondStopNeedsANewIdlePeriod() {
        hold.stop(wakeLightOn = true)
        polls(false, false, false)
        hold.release()
        hold.stop(wakeLightOn = true)
        polls(true)
        assertTrue(hold.isHeld)
    }
}
