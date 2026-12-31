package com.nightcinder.c4mediaremote.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The service itself is an Android Service, so its wiring cannot run in a plain JVM
 * unit test. These checks guard the production call sites that connect it to the
 * coordinator exercised by [CustomActionCoordinatorTest].
 */
class MediaRemoteServiceWiringTest {

    private val serviceSource: String by lazy {
        val file = File("src/main/java/com/nightcinder/c4mediaremote/service/MediaRemoteService.kt")
        assertTrue("missing ${file.absolutePath}", file.isFile)
        file.readText()
    }

    @Test
    fun customActionsAreSubmittedToTheCoordinator() {
        assertTrue(serviceSource.contains("private lateinit var actions: CustomActionCoordinator"))
        assertTrue(serviceSource.contains("actions.submit(CustomAction.MUTE_TOGGLE)"))
        assertTrue(serviceSource.contains("actions.submit(CustomAction.CYCLE_ROOM)"))
        assertTrue(serviceSource.contains("actions.submit(CustomAction.LOCK_ROOM)"))
    }

    @Test
    fun statusPollTakesTokenBeforeTheRequestAndAppliesThroughCoordinator() {
        val poll = serviceSource.substringAfter("private fun startStatusPolling()")
        val tokenAt = poll.indexOf("val token = actions.pollToken()")
        val requestAt = poll.indexOf("buildClient().status()")
        assertTrue("poll token missing", tokenAt >= 0)
        assertTrue("poll token must be taken before the request", requestAt > tokenAt)
        assertTrue(poll.contains("actions.applyPolledMute(status.muted, token)"))
        assertTrue(poll.contains("actions.applyPolledRoom(status.activeRoom, token)"))
        assertFalse(serviceSource.contains("syncRoomFromBridge"))
        assertFalse(serviceSource.contains("val toMute = !muted"))
    }

    @Test
    fun playbackStateAndMetadataUseCoordinatorState() {
        assertTrue(serviceSource.contains("if (actions.muted)"))
        assertTrue(serviceSource.contains("if (roomLock.locked)"))
        assertTrue(serviceSource.contains("actions.activeRoomName"))
    }
}
