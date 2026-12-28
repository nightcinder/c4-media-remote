package com.nightcinder.c4mediaremote.alarm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AlarmVisibilityTest {

    private val manifest: Element by lazy {
        val file = File("src/main/AndroidManifest.xml")
        assertTrue("missing ${file.absolutePath}", file.isFile)
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(file)
            .documentElement
    }

    private fun androidName(element: Element): String? =
        element.getAttributeNS("http://schemas.android.com/apk/res/android", "name")
            .takeIf { it.isNotEmpty() }

    @Test
    fun manifestQueriesShowAlarmsSoHandlingAppsAreVisible() {
        val actions = manifest.getElementsByTagName("queries")
            .let { queries ->
                (0 until queries.length)
                    .map { queries.item(it) as Element }
                    .flatMap { query ->
                        val intents = query.getElementsByTagName("intent")
                        (0 until intents.length).flatMap { intentIndex ->
                            val intent = intents.item(intentIndex) as Element
                            val actionNodes = intent.getElementsByTagName("action")
                            (0 until actionNodes.length).mapNotNull {
                                androidName(actionNodes.item(it) as Element)
                            }
                        }
                    }
            }
        assertTrue(
            "the SHOW_ALARMS query makes visible only apps that handle SHOW_ALARMS, " +
                "so PendingIntent.getCreatorPackage() reports the next alarm's owner " +
                "only for those apps on Android 11+; found $actions",
            actions.contains("android.intent.action.SHOW_ALARMS"),
        )
    }

    @Test
    fun queriesDoesNotHardCodeGoogleClock() {
        val queries = manifest.getElementsByTagName("queries")
        assertTrue("no <queries> element", queries.length > 0)
        for (i in 0 until queries.length) {
            val query = queries.item(i) as Element
            val names = mutableListOf(androidName(query))
            val children = query.getElementsByTagName("*")
            for (j in 0 until children.length) {
                names.add(androidName(children.item(j) as Element))
            }
            assertFalse(
                "queries must not name Google Clock; the app reports the package Android " +
                    "returns for apps that handle SHOW_ALARMS, and the server owns the allow-list",
                query.textContent.contains("com.google.android.deskclock") ||
                    names.contains("com.google.android.deskclock"),
            )
        }
    }
}
