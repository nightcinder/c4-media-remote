package com.nightcinder.c4mediaremote

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Guards that CI still runs the unit tests, lint and a debug build for pushes to main and pull
// requests.
class CiWorkflowTest {

    private val workflow: String by lazy {
        val file = File("../.github/workflows/ci.yml")
        assertTrue("missing ${file.absolutePath}", file.isFile)
        file.readText()
    }

    @Test
    fun ciRunsUnitTestsOnPullRequestsAndMain() {
        assertTrue("no pull_request trigger", workflow.contains("\n  pull_request:"))
        assertTrue(
            "no push to main trigger",
            Regex("""\n  push:\s*\n\s*branches:\s*\[main]""").containsMatchIn(workflow),
        )
        // The whole line, so that a dropped or commented-out task fails.
        assertTrue(
            "no step that runs the unit tests, lint and build",
            Regex("""\n\s*run: \./gradlew --no-daemon testDebugUnitTest lintDebug assembleDebug\r?\n""")
                .containsMatchIn(workflow),
        )
    }
}
