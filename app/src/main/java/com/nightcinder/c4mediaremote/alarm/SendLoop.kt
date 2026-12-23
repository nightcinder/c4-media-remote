package com.nightcinder.c4mediaremote.alarm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The single worker that decides when to send. Triggers are conflated and one send runs
 * at a time. [reload], [trigger], [networkAvailable] and [retryNow] may be called from
 * any thread.
 */
class SendLoop(private val backoff: Backoff = Backoff()) {

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val reloadRequested = AtomicBoolean(true)
    private val changed = AtomicBoolean(false)

    /** True while there is something the server has not stored yet and a send is still wanted. */
    @Volatile
    private var pending = false

    /** The default network as last reported, or null before the first report. */
    @Volatile
    private var network: Any? = null

    /** The settings were saved: read them again, then send if the feature is on. */
    fun reload() {
        reloadRequested.set(true)
        wake.trySend(Unit)
    }

    /** Something worth reporting happened: send, with the backoff starting over. */
    fun trigger() {
        changed.set(true)
        wake.trySend(Unit)
    }

    /**
     * [id] is now the default network. A trigger, and on a different network than the one a
     * wrong token answer came from, it also ends that block.
     */
    fun networkAvailable(id: Any) {
        network = id
        trigger()
    }

    /** A good moment to retry (screen on). Does nothing unless a send is still pending. */
    fun retryNow() {
        if (pending) wake.trySend(Unit)
    }

    /**
     * Runs until cancelled.
     *
     * @param configure reads the settings and returns whether to send at all. If it throws,
     * it is called again after the backoff delay.
     * @param send makes one attempt.
     * @param onBlockedTrigger called for a trigger that is not sent because of a wrong token.
     */
    suspend fun run(
        configure: suspend () -> Boolean,
        send: suspend () -> Outcome,
        onBlockedTrigger: () -> Unit = {},
    ) {
        var enabled = false
        var blocked = false
        var blockedOn: Any? = null
        while (true) {
            // The flags below carry the work, so a signal already queued for them is spent.
            wake.tryReceive()

            if (reloadRequested.getAndSet(false)) {
                backoff.reset()
                val result = attempt { configure() }
                if (result == null) {
                    reloadRequested.set(true)
                    pause(backoff.next())
                    continue
                }
                enabled = result
                blocked = false
                pending = enabled
            }

            if (blocked) {
                val now = network
                if (blockedOn == null) {
                    // Sent before the first report, so the first one names that network.
                    blockedOn = now
                } else if (now != blockedOn) {
                    blocked = false
                    pending = true
                    backoff.reset()
                }
            }

            if (changed.getAndSet(false) && enabled) {
                if (blocked) {
                    onBlockedTrigger()
                } else {
                    pending = true
                    backoff.reset()
                }
            }

            var retryInMs: Long? = null
            if (pending) {
                // Cleared before sending, so a trigger that arrives during the send is not lost.
                pending = false
                val sentOn = network
                when (attempt { send() } ?: Outcome.RETRY) {
                    Outcome.RETRY, Outcome.CERTIFICATE_CHANGED -> {
                        pending = true
                        retryInMs = backoff.next()
                    }
                    Outcome.WRONG_TOKEN -> {
                        blocked = true
                        blockedOn = sentOn
                    }
                    Outcome.STORED, Outcome.REJECTED -> backoff.reset()
                    // Still unsent, but no timer: a network trigger or the screen turning on tries again.
                    Outcome.AWAY -> {
                        pending = true
                        backoff.reset()
                    }
                }
            }

            pause(retryInMs)
        }
    }

    /** Waits for a signal, or at most [timeoutMs] when it is not null. */
    private suspend fun pause(timeoutMs: Long?) {
        if (timeoutMs == null) wake.receive() else withTimeoutOrNull(timeoutMs) { wake.receive() }
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
}
