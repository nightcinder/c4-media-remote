package com.nightcinder.c4mediaremote.alarm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class AlarmProtocolTest {

    @Test
    fun payloadCarriesAlarmAndPackage() {
        val json = JSONObject(alarmPayload(1_800_000_000_000L, "com.google.android.deskclock", 1_799_999_000_000L))
        assertEquals(1_800_000_000_000L, json.getLong("next_alarm_ms"))
        assertEquals("com.google.android.deskclock", json.getString("package"))
        assertEquals(1_799_999_000_000L, json.getLong("sent_at_ms"))
        assertEquals(3, json.length())
    }

    @Test
    fun payloadSendsExplicitNullsWhenNoAlarmIsSet() {
        val json = JSONObject(alarmPayload(null, null, 5L))
        assertTrue(json.has("next_alarm_ms") && json.isNull("next_alarm_ms"))
        assertTrue(json.has("package") && json.isNull("package"))
        assertEquals(3, json.length())
    }

    @Test
    fun payloadKeepsUnknownPackageNullWhenAnAlarmIsSet() {
        val json = JSONObject(alarmPayload(1_800_000_000_000L, null, 5L))
        assertEquals(1_800_000_000_000L, json.getLong("next_alarm_ms"))
        assertTrue(json.has("package") && json.isNull("package"))
    }

    @Test
    fun payloadReportsAnotherAppsPackageAsItIs() {
        val json = JSONObject(alarmPayload(1_800_000_000_000L, "com.example.alarmclock", 5L))
        assertEquals("com.example.alarmclock", json.getString("package"))
    }

    @Test
    fun httpCodeDecidesTheOutcome() {
        assertEquals(Outcome.STORED, outcomeFor(200))
        assertEquals(Outcome.WRONG_TOKEN, outcomeFor(403))
        assertEquals(Outcome.REJECTED, outcomeFor(400))
        for (code in listOf(null, 201, 204, 302, 401, 404, 500, 503)) {
            assertEquals("code $code", Outcome.RETRY, outcomeFor(code))
        }
    }

    @Test
    fun backoffDoublesFrom30SecondsTo15MinutesAndResets() {
        val backoff = Backoff()
        val delays = List(7) { backoff.next() / 1000 }
        assertEquals(listOf(30L, 60L, 120L, 240L, 480L, 900L, 900L), delays)
        backoff.reset()
        assertEquals(30_000L, backoff.next())
    }

    @Test
    fun postSendsPathHeadersAndBody() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val request = StringBuilder()
            val serving = thread {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    var length = 0
                    while (true) {
                        val line = input.readLine()
                        if (line.isNullOrEmpty()) break
                        request.appendLine(line)
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            length = line.substringAfter(':').trim().toInt()
                        }
                    }
                    repeat(length) { request.append(input.read().toChar()) }
                    socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".toByteArray())
                }
            }

            val code = sendAlarm({ it.openConnection() }, "127.0.0.1", server.localPort, "test-token", """{"a":1}""").httpCode
            serving.join(5_000)

            assertEquals(403, code)
            assertTrue(request.startsWith("POST /alarm HTTP/1.1"))
            assertTrue(request.contains("X-Arrival-Token: test-token"))
            assertTrue(request.contains("Content-Type: application/json"))
            assertTrue(request.endsWith("""{"a":1}"""))
        }
    }

    @Test
    fun postReturnsNullWhenTheConnectionIsRefused() {
        val freePort = ServerSocket(0).use { it.localPort }
        assertNull(sendAlarm({ it.openConnection() }, "127.0.0.1", freePort, "test-token", "{}").httpCode)
    }
}
