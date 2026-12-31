package com.nightcinder.c4mediaremote.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaCardStateTest {

    private val card = MediaCardState(idlePollsBeforeHide = 3)

    private fun playing() {
        assertTrue(card.onPollSuccess(hasNowPlaying = true, alwaysOn = false, stopHeld = false))
    }

    @Test
    fun activeCardStaysActiveThroughThreeFailedPollsAndKeepsTheError() {
        playing()
        assertTrue(card.mediaActive)

        repeat(3) { attempt ->
            card.onPollFailure("certificate changed")
            assertTrue("hidden after failure ${attempt + 1}", card.mediaActive)
            assertEquals("certificate changed", card.connectionError)
            assertEquals(0, card.idleStreak)
        }
    }

    @Test
    fun activeCardHidesAfterThreeSuccessfulIdlePolls() {
        playing()

        assertFalse(card.onPollSuccess(hasNowPlaying = false, alwaysOn = false, stopHeld = false))
        assertTrue(card.mediaActive)
        assertEquals(1, card.idleStreak)

        assertFalse(card.onPollSuccess(hasNowPlaying = false, alwaysOn = false, stopHeld = false))
        assertTrue(card.mediaActive)
        assertEquals(2, card.idleStreak)

        assertTrue(card.onPollSuccess(hasNowPlaying = false, alwaysOn = false, stopHeld = false))
        assertFalse(card.mediaActive)
        assertEquals(3, card.idleStreak)
    }

    @Test
    fun aFailedPollBetweenIdlePollsDoesNotBreakTheIdleStreak() {
        playing()
        card.onPollSuccess(hasNowPlaying = false, alwaysOn = false, stopHeld = false)
        card.onPollSuccess(hasNowPlaying = false, alwaysOn = false, stopHeld = false)
        card.onPollFailure("timeout")
        assertTrue(card.mediaActive)
        assertEquals(2, card.idleStreak)

        assertTrue(card.onPollSuccess(hasNowPlaying = false, alwaysOn = false, stopHeld = false))
        assertFalse(card.mediaActive)
    }

    @Test
    fun anIdleCardStaysIdleOnFailureAndShowsTheError() {
        card.onPollFailure("connection refused")
        assertFalse(card.mediaActive)
        assertEquals(0, card.idleStreak)
        assertEquals("connection refused", card.connectionError)
    }

    @Test
    fun aSuccessfulPollClearsTheError() {
        playing()
        card.onPollFailure("certificate changed")
        assertEquals("certificate changed", card.connectionError)

        card.onPollSuccess(hasNowPlaying = true, alwaysOn = false, stopHeld = false)
        assertNull(card.connectionError)
    }

    @Test
    fun alwaysShowControlsKeepsTheCardActiveThroughIdlePollsAndKeepsErrorsVisible() {
        card.onPollSuccess(hasNowPlaying = true, alwaysOn = true, stopHeld = false)
        repeat(3) {
            assertFalse(card.onPollSuccess(hasNowPlaying = false, alwaysOn = true, stopHeld = false))
            assertTrue(card.mediaActive)
            assertEquals(0, card.idleStreak)
        }

        card.onPollFailure("certificate changed")
        assertTrue(card.mediaActive)
        assertEquals("certificate changed", card.connectionError)
    }

    @Test
    fun playbackBringsAnIdleCardBackImmediately() {
        playing()
        repeat(3) { card.onPollSuccess(hasNowPlaying = false, alwaysOn = false, stopHeld = false) }
        assertFalse(card.mediaActive)

        assertTrue(card.onPollSuccess(hasNowPlaying = true, alwaysOn = false, stopHeld = false))
        assertTrue(card.mediaActive)
        assertEquals(0, card.idleStreak)
    }

    @Test
    fun stopHoldKeepsTheCardHiddenUntilReleased() {
        playing()
        assertTrue(card.onStopHeld())
        assertFalse(card.mediaActive)
        assertEquals(0, card.idleStreak)

        assertFalse(card.onPollSuccess(hasNowPlaying = true, alwaysOn = false, stopHeld = true))
        assertFalse(card.mediaActive)
        // Stop hid the card; a failure leaves it hidden and does not reset the hold.
        card.onPollFailure("timeout")
        assertFalse(card.mediaActive)
    }

    @Test
    fun noBridgeGoesIdleClearsTheErrorAndResetsTheStreak() {
        playing()
        card.onPollFailure("certificate changed")
        card.onPollSuccess(hasNowPlaying = false, alwaysOn = false, stopHeld = false)
        assertEquals(1, card.idleStreak)

        assertTrue(card.showNoBridge())
        assertFalse(card.mediaActive)
        assertNull(card.connectionError)
        assertEquals(0, card.idleStreak)
    }

    @Test
    fun commandOutcomesChangeOnlyTheError() {
        playing()
        card.onCommandFailure("unauthorized (check token)")
        assertTrue(card.mediaActive)
        assertEquals("unauthorized (check token)", card.connectionError)

        card.onCommandSuccess()
        assertTrue(card.mediaActive)
        assertNull(card.connectionError)
    }
}
