package com.nightcinder.c4mediaremote

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Guards that CI still runs the JVM unit tests for pushes to main and pull requests.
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
        assertTrue(
            "no unit test step",
            workflow.contains("run: ./gradlew --no-daemon testDebugUnitTest"),
        )
    }
}
