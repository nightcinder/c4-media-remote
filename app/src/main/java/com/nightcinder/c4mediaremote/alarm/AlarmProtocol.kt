package com.nightcinder.c4mediaremote.alarm

import com.nightcinder.c4mediaremote.net.Opener
import com.nightcinder.c4mediaremote.net.PinnedTls
import com.nightcinder.c4mediaremote.net.serverUrl
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** What to do after one attempt to send the alarm. */
enum class Outcome {
    /** The server stored it. */
    STORED,

    /** Wrong token: send nothing more until the settings are saved or the network changes. */
    WRONG_TOKEN,

    /** Bad request: no quick retry; the next trigger or heartbeat tries again. */
    REJECTED,

    /** Anything else: retry with backoff. */
    RETRY,

    /** Not the pinned certificate, so nothing was sent: retry with backoff. */
    CERTIFICATE_CHANGED,

    /** Not on the home network, so nothing was sent: no timed retry. */
    AWAY,
}

/** [httpCode] is null when there was no HTTP response. */
fun outcomeFor(httpCode: Int?): Outcome = when (httpCode) {
    200 -> Outcome.STORED
    403 -> Outcome.WRONG_TOKEN
    400 -> Outcome.REJECTED
    else -> Outcome.RETRY
}

/** Retry delays: [initialMs], doubling up to [maxMs]. */
class Backoff(
    private val initialMs: Long = 30_000L,
    private val maxMs: Long = 15 * 60_000L,
) {
    private var nextMs = initialMs

    fun next(): Long = nextMs.also { nextMs = (nextMs * 2).coerceAtMost(maxMs) }

    fun reset() {
        nextMs = initialMs
    }
}

/** Body of POST /alarm. Both alarm fields are JSON null when no alarm is set; package is also null when its owner is unknown. */
fun alarmPayload(nextAlarmMs: Long?, packageName: String?, sentAtMs: Long): String =
    JSONObject()
        .put("next_alarm_ms", nextAlarmMs ?: JSONObject.NULL)
        .put("package", packageName ?: JSONObject.NULL)
        .put("sent_at_ms", sentAtMs)
        .toString()

/** The result of one attempt, and the HTTP status behind it, if there was one. */
data class Attempt(val outcome: Outcome, val httpCode: Int?)

/**
 * Posts [body] when [open] is not null, that is, when the phone may send now. With a [pin] it
 * uses HTTPS and sends only to the server with that certificate.
 */
fun sendAlarm(
    open: Opener?,
    address: String,
    port: Int,
    token: String,
    body: String,
    pin: String? = null,
): Attempt {
    if (open == null) return Attempt(Outcome.AWAY, null)
    val tls = pin?.let(::PinnedTls)
    val code = postAlarm(serverUrl(address, port, pin), token, body, open, tls)
    val outcome = if (tls?.certificateChanged == true) Outcome.CERTIFICATE_CHANGED else outcomeFor(code)
    return Attempt(outcome, code)
}

/**
 * Blocking POST of [body]. Returns the HTTP status, or null when no response arrived.
 * Redirects are not followed, so a captive portal cannot pass for success or receive the token.
 */
private fun postAlarm(server: String, token: String, body: String, open: Opener, tls: PinnedTls?): Int? {
    var conn: HttpURLConnection? = null
    return try {
        val bytes = body.toByteArray(Charsets.UTF_8)
        conn = open(URL("$server/alarm")) as HttpURLConnection
        tls?.secure(conn)
        conn.requestMethod = "POST"
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.useCaches = false
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("X-Arrival-Token", token)
        conn.setRequestProperty("Content-Type", "application/json")
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(bytes.size)
        conn.outputStream.use { it.write(bytes) }
        conn.responseCode.takeIf { it > 0 }
    } catch (e: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

private const val TIMEOUT_MS = 5_000
