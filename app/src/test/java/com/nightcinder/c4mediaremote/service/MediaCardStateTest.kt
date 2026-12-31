package com.nightcinder.c4mediaremote.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaCardStateTest {

    private var now = 0L
    private val card = MediaCardState(
        idlePollsBeforeHide = 3,
        failureHideAfterMs = 60_000L,
        clock = { now },
    )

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

    @Test
    fun aFailedFirstPollWithAlwaysShowControlsActivatesTheCard() {
        assertTrue(card.onPollFailure("certificate changed", alwaysOn = true, stopHeld = false))
        assertTrue(card.mediaActive)
        assertEquals("certificate changed", card.connectionError)
        assertEquals(0, card.idleStreak)
    }

    @Test
    fun aFailedFirstPollWithAlwaysShowControlsOffDoesNotActivateTheCard() {
        assertFalse(card.onPollFailure("certificate changed", alwaysOn = false, stopHeld = false))
        assertFalse(card.mediaActive)
        assertEquals("certificate changed", card.connectionError)
    }

    @Test
    fun activeCardHidesAfterFailureLimitExpires() {
        playing()
        assertTrue(card.mediaActive)

        card.onPollFailure("timeout", alwaysOn = false, stopHeld = false)
        now += 59_999L
        assertFalse(card.onPollFailure("timeout", alwaysOn = false, stopHeld = false))
        assertTrue(card.mediaActive)

        now += 1L
        assertTrue(card.onPollFailure("timeout", alwaysOn = false, stopHeld = false))
        assertFalse(card.mediaActive)
        assertEquals("timeout", card.connectionError)

        // Further failures keep the card hidden.
        now += 60_000L
        assertFalse(card.onPollFailure("timeout", alwaysOn = false, stopHeld = false))
        assertFalse(card.mediaActive)
    }

    @Test
    fun aSuccessfulPollRestartsTheFailureWindow() {
        playing()
        card.onPollFailure("timeout")
        now += 50_000L
        assertTrue(card.mediaActive)

        card.onPollSuccess(hasNowPlaying = true, alwaysOn = false, stopHeld = false)
        now += 50_000L
        card.onPollFailure("timeout")
        assertTrue(card.mediaActive)

        now += 59_999L
        assertFalse(card.onPollFailure("timeout"))
        assertTrue(card.mediaActive)

        now += 1L
        assertTrue(card.onPollFailure("timeout"))
        assertFalse(card.mediaActive)
    }

    @Test
    fun aFailureWhileIdleDoesNotActivateTheCardButShowsTheErrorEverywhere() {
        assertFalse(card.onPollFailure("connection refused", alwaysOn = false, stopHeld = false))
        assertFalse(card.mediaActive)
        assertEquals("connection refused", card.connectionError)
        assertEquals(
            "Controller unreachable: connection refused",
            card.errorSubtitle(),
        )
        assertEquals(
            "Controller unreachable: connection refused",
            card.idleNotificationText(),
        )
        assertEquals(
            "Controller unreachable: connection refused",
            card.metadataArtist("Control4"),
        )
    }

    @Test
    fun idleTextAndMetadataFallBackWhenThereIsNoError() {
        assertEquals("Idle - nothing playing", card.idleNotificationText())
        assertEquals("Control4", card.metadataArtist("Control4"))
        assertNull(card.errorSubtitle())

        playing()
        card.onPollFailure("timeout")
        assertEquals("Controller unreachable: timeout", card.idleNotificationText())
        assertEquals("Controller unreachable: timeout", card.metadataArtist("Artist"))

        card.onPollSuccess(hasNowPlaying = true, alwaysOn = false, stopHeld = false)
        assertEquals("Idle - nothing playing", card.idleNotificationText())
        assertEquals("Artist", card.metadataArtist("Artist"))
    }

    @Test
    fun stopHoldSuppressesActivationOnFailureEvenWithAlwaysShowControls() {
        playing()
        assertTrue(card.onStopHeld())
        assertFalse(card.mediaActive)

        assertFalse(card.onPollFailure("timeout", alwaysOn = true, stopHeld = true))
        assertFalse(card.mediaActive)

        // A hold is not cleared by a failure; once released, Always show controls can activate.
        assertTrue(card.onPollFailure("timeout", alwaysOn = true, stopHeld = false))
        assertTrue(card.mediaActive)
    }

    @Test
    fun alwaysShowControlsHidesAfterTheFailureTimeoutAndStaysHiddenUntilSuccess() {
        assertTrue(card.onPollFailure("timeout", alwaysOn = true, stopHeld = false))
        assertTrue(card.mediaActive)

        now += 60_000L
        assertTrue(card.onPollFailure("timeout", alwaysOn = true, stopHeld = false))
        assertFalse(card.mediaActive)
        assertEquals("timeout", card.connectionError)

        // Further failed polls stay hidden instead of flickering the card back on.
        now += 3_000L
        assertFalse(card.onPollFailure("timeout", alwaysOn = true, stopHeld = false))
        assertFalse(card.mediaActive)

        // A successful poll resets the run and Always show controls can show the card again.
        assertTrue(card.onPollSuccess(hasNowPlaying = false, alwaysOn = true, stopHeld = false))
        assertTrue(card.mediaActive)
        assertNull(card.connectionError)
    }

    @Test
    fun stopAndStartResetsTheFailureTimeoutLatch() {
        assertTrue(card.onPollFailure("timeout", alwaysOn = true, stopHeld = false))
        now += 60_000L
        assertTrue(card.onPollFailure("timeout", alwaysOn = true, stopHeld = false))
        assertFalse(card.mediaActive)

        // Stop resets the failure run; Start then allows Always show controls again.
        assertFalse(card.onStopHeld())
        now += 1_000L
        assertTrue(card.onPollFailure("timeout", alwaysOn = true, stopHeld = false))
        assertTrue(card.mediaActive)
    }
}
