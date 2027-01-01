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
    fun ciRunsTheScansAndSubmitsDependencies() {
        // Each pattern starts at the line's indent, so that a commented-out line fails.
        val lines = listOf(
            """python3 tools/check_public\.py""",
            """"\${'$'}RUNNER_TEMP/betterleaks" git \. .*""",
            // Without these a secret added while resolving a merge is missed.
            """--include=merges,commit-messages \\""",
            // The write token must stay on main.
            """if: github\.event_name == 'push' && github\.ref == 'refs/heads/main'""",
            """uses: gradle/actions/dependency-submission@[0-9a-f]{40}.*""",
        )
        for (line in lines) {
            assertTrue("missing in ci.yml: $line", Regex("""\n\s*(?:- )?$line\r?\n""").containsMatchIn(workflow))
        }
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
