package com.nightcinder.c4mediaremote.alarm

import kotlinx.coroutines.flow.MutableStateFlow

/** The phone's next alarm clock as last read. Both fields are null when none is set; packageName is also null when its owner is unknown. */
data class NextAlarm(val triggerMs: Long?, val packageName: String?)

/** Result of the last send attempt. */
data class SendResult(val outcome: Outcome, val httpCode: Int?, val atMs: Long) {
    val text: String
        get() = when (outcome) {
            Outcome.STORED -> "Sent"
            Outcome.WRONG_TOKEN -> "Wrong token"
            Outcome.REJECTED -> "Rejected by server ($httpCode)"
            Outcome.AWAY -> "Not on the home network, nothing sent"
            Outcome.CERTIFICATE_CHANGED -> "Certificate changed, nothing sent, retrying"
            Outcome.RETRY ->
                if (httpCode == null) "Waiting for home network" else "Server error $httpCode, retrying"
        }
}

data class AlarmStatus(
    val mode: Mode = Mode.NOT_RUNNING,
    val seen: NextAlarm? = null,
    val result: SendResult? = null,
) {
    enum class Mode { NOT_RUNNING, OFF, NOT_SET_UP, ON }
}

/** Process-wide status, written by [AlarmReporter] and shown by the settings screen. */
object AlarmState {
    val status = MutableStateFlow(AlarmStatus())
}
