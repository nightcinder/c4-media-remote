package com.nightcinder.c4mediaremote.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the status-poll integration path in MediaRemoteService, which cannot run in a
 * plain JVM unit test. Deleting the failure branch's call to MediaCardState.onPollFailure
 * (or sending failures through the idle-poll reducer again) must fail this test.
 */
class MediaPollWiringTest {

    private val service: String by lazy {
        val file = File("src/main/java/com/nightcinder/c4mediaremote/service/MediaRemoteService.kt")
        assertTrue("missing ${file.absolutePath}", file.isFile)
        file.readText()
    }

    private val pollLoop: String by lazy {
        val start = service.indexOf("private fun startStatusPolling()")
        assertTrue("startStatusPolling not found", start >= 0)
        val end = service.indexOf("private suspend fun hasBridge()", start)
        assertTrue("hasBridge not found after poll loop", end > start)
        service.substring(start, end)
    }

    @Test
    fun failedPollsRecordTheErrorWithoutApplyingAnIdlePollOrTouchingStopHold() {
        val failure = pollLoop.substringAfter("}.onFailure { e ->")
            .substringBefore("}\n                )")
        assertTrue(
            "failed poll must call card.onPollFailure with alwaysOn and stopHeld",
            Regex("""card\.onPollFailure\(""").containsMatchIn(failure),
        )
        assertTrue(
            "failed poll must pass alwaysShowControls and Stop hold state",
            failure.contains("alwaysOn = alwaysOn") && failure.contains("stopHeld = stopHold.isHeld"),
        )
        assertTrue(
            "failed poll must refresh metadata with the error",
            failure.contains("updateMetadata()"),
        )
        assertFalse(
            "failed poll must not apply a poll result",
            failure.contains("applyPollResult(") || failure.contains("onPollSuccess("),
        )
        assertFalse(
            "failed poll must not feed MediaStopHold",
            failure.contains("stopHold.onPoll("),
        )
    }

    @Test
    fun idleNotificationAndMetadataCarryTheConnectionError() {
        assertTrue(service.contains("setContentText(card.idleNotificationText())"))
        assertTrue(service.contains("card.metadataArtist(npArtist ?: npApp ?: sourceName ?: \"Control4\")"))
        assertTrue(service.contains("card.metadataArtist(sourceName ?: \"Control4\")"))
        assertTrue(service.contains("card.errorSubtitle()?.let { return it }"))
        assertTrue(service.contains("private val card = MediaCardState("))
        assertTrue(service.contains("FAILURE_HIDE_AFTER_MS = MediaCardState.DEFAULT_FAILURE_HIDE_AFTER_MS"))
    }

    @Test
    fun answeredPollsStillApplyTheResultAndUpdateStopHold() {
        val success = pollLoop.substringAfter("result.onSuccess { status ->")
            .substringBefore("}.onFailure { e ->")
        assertTrue(success.contains("stopHold.onPoll(hasNowPlaying)"))
        assertTrue(success.contains("applyPollResult(hasNowPlaying = hasNowPlaying"))
    }
}
