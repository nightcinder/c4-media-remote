package com.nightcinder.c4mediaremote.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Plain JVM tests cannot run the Android Service, so this guards the service's call sites:
// background work must go through ServiceWork, which rethrows cancellation and drops late
// results after destroy. Removing those calls would otherwise leave ServiceWorkTest green.
class MediaCancellationWiringTest {

    private val service: String by lazy {
        val file = File("src/main/java/com/nightcinder/c4mediaremote/service/MediaRemoteService.kt")
        assertTrue("missing ${file.absolutePath}", file.isFile)
        file.readText()
    }

    @Test
    fun backgroundWorkGoesThroughServiceWork() {
        assertFalse(
            "direct scope.launch bypasses the destroy check",
            service.contains("scope.launch"),
        )
        assertFalse(
            "runCatching around suspend calls turns cancellation into failure",
            service.contains("runCatching"),
        )
        assertFalse(
            "local guarded() replaced by ServiceWork.guarded(), which rethrows cancellation",
            service.contains("private suspend fun <T> guarded"),
        )
        assertTrue(service.contains("work.launch"))
        assertTrue(service.contains("work.runCall"))
        assertTrue(service.contains("work.launchCall"))
        assertTrue(service.contains("work.catching"))
    }

    @Test
    fun onDestroyDestroysWorkBeforeReleasingTheSession() {
        val block = Regex("""override fun onDestroy\(\) \{.*?\n    \}""", RegexOption.DOT_MATCHES_ALL)
            .find(service)?.value
        assertNotNull("onDestroy not found", block)
        val destroy = block!!.indexOf("work.destroy()")
        val release = block.indexOf("session.release()")
        assertTrue("onDestroy must call work.destroy()", destroy >= 0)
        assertTrue("onDestroy must release the session after work.destroy()", release > destroy)
    }

    @Test
    fun stateUpdatesRefuseToTouchTheReleasedSession() {
        for (method in listOf("setMediaActive", "updatePlaybackState", "updateMetadata", "refreshNotification")) {
            val block = Regex("""private fun $method\([^)]*\)[^{]*\{.*?\n    \}""", RegexOption.DOT_MATCHES_ALL)
                .find(service)?.value
            assertNotNull("$method not found", block)
            assertTrue(
                "$method must ignore calls after destroy",
                block!!.contains("if (work.isDestroyed()) return"),
            )
        }
    }
}
