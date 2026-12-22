package com.nightcinder.c4mediaremote.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.nightcinder.c4mediaremote.net.Opener
import com.nightcinder.c4mediaremote.net.homeNetworkId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The saved wake light settings. */
data class AlarmConfig(
    val enabled: Boolean,
    val address: String,
    val port: Int,
    val token: String,
    /** Fingerprint of the server's certificate. Null means plain HTTP. */
    val pin: String? = null,
) {
    /** True when there is somewhere to send and a token to send with. */
    val isSetUp: Boolean get() = address.isNotBlank() && token.isNotBlank()

    /** Leaves the token out. */
    override fun toString() = "AlarmConfig(enabled=$enabled, isSetUp=$isSetUp)"
}

/**
 * Sends the phone's next alarm clock to the wake light server. Owned by MediaRemoteService:
 * create it in onCreate and [close] it in onDestroy, both on the main thread.
 * [route] is HomeGate.opener: when it returns null, nothing is sent.
 *
 * Failures are quiet: no notification, and one log line each time the result changes.
 */
class AlarmReporter(
    context: Context,
    private val loadConfig: suspend () -> AlarmConfig,
    private val route: suspend () -> Opener?,
) {
    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(AlarmManager::class.java)
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)

    // Main thread, so registering and close() cannot overlap. Network I/O moves to Dispatchers.IO.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val loop = SendLoop()
    private var config = AlarmConfig(enabled = false, address = "", port = 0, token = "")
    private var listening = false

    /** Held from a heartbeat to the end of its send attempt; the timeout covers a send that never starts. */
    private val heartbeatLock = appContext.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "c4mediaremote:alarm-heartbeat")
        .apply { setReferenceCounted(false) }
    private var lastLogged: String? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> loop.retryNow()
                ACTION_HEARTBEAT -> {
                    // The alarm keeps the CPU awake only until onReceive returns; the send runs after it.
                    heartbeatLock.acquire(HEARTBEAT_LOCK_MS)
                    scheduleHeartbeat()
                    loop.trigger()
                }
                else -> loop.trigger()
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = loop.networkAvailable(network)
    }

    // Home Wi-Fi can join without becoming the default network, and its addresses, which the
    // home check reads, can arrive after it does. Once per network and addresses, not per update.
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        private val seen = mutableMapOf<Network, String>()

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val id = homeNetworkId(linkProperties).orEmpty()
            if (seen.put(network, id) != id) loop.trigger()
        }

        override fun onLost(network: Network) {
            seen.remove(network)
        }
    }

    // An AlarmManager alarm, because a coroutine delay stands still while the phone sleeps.
    // It is not an alarm clock, so it never shows up as the phone's next alarm.
    private val heartbeat: PendingIntent = PendingIntent.getBroadcast(
        appContext,
        0,
        Intent(ACTION_HEARTBEAT).setPackage(appContext.packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    init {
        // Keep last: the coroutine starts at once and uses the fields above.
        scope.launch { loop.run(::configure, ::sendAndRelease, ::onBlockedTrigger) }
    }

    /** True when the wake light is on and set up, as of the last read of the settings. */
    val isOn: Boolean get() = config.enabled && config.isSetUp

    /** Call after the settings are saved. */
    fun onSettingsChanged() = loop.reload()

    fun close() {
        scope.cancel()
        stopListening()
        releaseHeartbeatLock()
        AlarmState.status.value = AlarmStatus(AlarmStatus.Mode.NOT_RUNNING)
    }

    private suspend fun configure(): Boolean {
        config = loadConfig()
        val mode = when {
            !config.enabled -> AlarmStatus.Mode.OFF
            !config.isSetUp -> AlarmStatus.Mode.NOT_SET_UP
            else -> AlarmStatus.Mode.ON
        }
        AlarmState.status.value = AlarmStatus(mode)
        val on = mode == AlarmStatus.Mode.ON
        if (on) startListening() else stopListening()
        return on
    }

    private suspend fun sendAndRelease(): Outcome =
        try {
            send()
        } finally {
            releaseHeartbeatLock()
        }

    private fun onBlockedTrigger() {
        showNextAlarm()
        releaseHeartbeatLock()
    }

    private fun releaseHeartbeatLock() {
        if (heartbeatLock.isHeld) heartbeatLock.release()
    }

    private suspend fun send(): Outcome {
        val target = config
        // Read now, at send time: a retry must carry the alarm as it is at that moment.
        val next = showNextAlarm()
        val body = alarmPayload(next.triggerMs, next.packageName, System.currentTimeMillis())
        val open = route()
        val attempt = withContext(Dispatchers.IO) {
            sendAlarm(open, target.address, target.port, target.token, body, target.pin)
        }
        val result = SendResult(attempt.outcome, attempt.httpCode, System.currentTimeMillis())
        AlarmState.status.value = AlarmState.status.value.copy(result = result)
        if (result.text != lastLogged) {
            lastLogged = result.text
            Log.i(TAG, "alarm: ${result.text}")
        }
        return result.outcome
    }

    private fun readNextAlarm(): NextAlarm {
        val info = alarmManager.nextAlarmClock
        return NextAlarm(info?.triggerTime, info?.showIntent?.creatorPackage)
    }

    private fun showNextAlarm(): NextAlarm {
        val next = readNextAlarm()
        AlarmState.status.value = AlarmState.status.value.copy(seen = next)
        return next
    }

    private fun startListening() {
        if (listening) return
        val filter = IntentFilter().apply {
            addAction(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(ACTION_HEARTBEAT)
        }
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        connectivity.registerDefaultNetworkCallback(networkCallback)
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            wifiCallback,
        )
        scheduleHeartbeat()
        listening = true
    }

    private fun stopListening() {
        if (!listening) return
        appContext.unregisterReceiver(receiver)
        connectivity.unregisterNetworkCallback(networkCallback)
        connectivity.unregisterNetworkCallback(wifiCallback)
        alarmManager.cancel(heartbeat)
        listening = false
    }

    private fun scheduleHeartbeat() {
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + HEARTBEAT_MS,
            heartbeat,
        )
    }

    private companion object {
        const val TAG = "AlarmReporter"
        const val ACTION_HEARTBEAT = "com.nightcinder.c4mediaremote.action.ALARM_HEARTBEAT"
        const val HEARTBEAT_MS = 6 * 60 * 60_000L
        /** Longer than one send attempt (connect and read timeouts together). */
        const val HEARTBEAT_LOCK_MS = 20_000L
    }
}
