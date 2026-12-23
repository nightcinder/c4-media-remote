package com.nightcinder.c4mediaremote.alarm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SendLoopTest {

    /** Each send announces itself on [sends] and then waits for the test to give its outcome. */
    private class Harness(val loop: SendLoop) {
        val sends = Channel<CompletableDeferred<Outcome>>(Channel.UNLIMITED)
        var enabled = true
        var blockedTriggers = 0

        suspend fun run() = loop.run(
            configure = { enabled },
            send = {
                val reply = CompletableDeferred<Outcome>()
                sends.send(reply)
                reply.await()
            },
            onBlockedTrigger = { blockedTriggers++ },
        )

        suspend fun answer(outcome: Outcome) {
            withTimeout(2_000) { sends.receive() }.complete(outcome)
        }

        suspend fun expectNoSend(forMs: Long = 200) {
            assertNull(withTimeoutOrNull(forMs) { sends.receive() })
        }
    }

    private fun loopTest(
        retryMs: Long = 60_000,
        enabled: Boolean = true,
        block: suspend CoroutineScope.(Harness) -> Unit,
    ) = runBlocking {
        val harness = Harness(SendLoop(Backoff(retryMs, retryMs * 4)))
        harness.enabled = enabled
        val job = launch { harness.run() }
        block(harness)
        job.cancelAndJoin()
    }

    @Test
    fun sendsOnceOnStartThenWaits() = loopTest { h ->
        h.answer(Outcome.STORED)
        h.expectNoSend()
    }

    @Test
    fun failedSendIsRetriedUntilStored() = loopTest(retryMs = 20) { h ->
        h.answer(Outcome.RETRY)
        h.answer(Outcome.RETRY)
        h.answer(Outcome.STORED)
        h.expectNoSend()
    }

    @Test
    fun aChangedCertificateIsRetriedLikeAnyFailure() = loopTest(retryMs = 20) { h ->
        h.answer(Outcome.CERTIFICATE_CHANGED)
        h.answer(Outcome.CERTIFICATE_CHANGED)
        h.answer(Outcome.STORED)
        h.expectNoSend()
    }

    @Test
    fun screenOnRetriesOnlyWhileASendIsPending() = loopTest { h ->
        h.answer(Outcome.RETRY)
        h.expectNoSend()
        h.loop.retryNow()
        h.answer(Outcome.STORED)
        delay(50)
        h.loop.retryNow()
        h.expectNoSend()
    }

    @Test
    fun wrongTokenStopsEverythingUntilSettingsAreSaved() = loopTest(retryMs = 20) { h ->
        h.answer(Outcome.WRONG_TOKEN)
        h.expectNoSend()
        h.loop.trigger()
        h.loop.retryNow()
        h.expectNoSend()
        assertEquals(1, h.blockedTriggers)
        h.loop.reload()
        h.answer(Outcome.STORED)
    }

    @Test
    fun wrongTokenBlockEndsOnADifferentNetworkOnly() = loopTest { h ->
        h.loop.networkAvailable("home")
        h.answer(Outcome.STORED)
        h.loop.networkAvailable("cafe")
        h.answer(Outcome.WRONG_TOKEN)
        h.loop.networkAvailable("cafe")
        h.loop.trigger()
        h.expectNoSend()
        h.loop.networkAvailable("home")
        h.answer(Outcome.STORED)
        h.expectNoSend()
    }

    @Test
    fun firstNetworkReportAfterAWrongTokenIsNotAChange() = loopTest { h ->
        h.answer(Outcome.WRONG_TOKEN)
        h.expectNoSend()
        h.loop.networkAvailable("home")
        h.expectNoSend()
        h.loop.networkAvailable("cafe")
        h.answer(Outcome.STORED)
    }

    @Test
    fun networkChangeDuringARefusedSendSendsAgain() = loopTest { h ->
        h.loop.networkAvailable("cafe")
        val first = withTimeout(2_000) { h.sends.receive() }
        h.loop.networkAvailable("home")
        first.complete(Outcome.WRONG_TOKEN)
        h.answer(Outcome.STORED)
        h.expectNoSend()
    }

    @Test
    fun rejectedWaitsForTheNextTrigger() = loopTest(retryMs = 20) { h ->
        h.answer(Outcome.REJECTED)
        h.loop.retryNow()
        h.expectNoSend()
        h.loop.trigger()
        h.answer(Outcome.STORED)
    }

    @Test
    fun awayHasNoTimedRetryButScreenOnAndTriggersTryAgain() = loopTest(retryMs = 20) { h ->
        h.answer(Outcome.AWAY)
        h.expectNoSend()
        h.loop.retryNow()
        h.answer(Outcome.AWAY)
        h.loop.trigger()
        h.answer(Outcome.STORED)
        h.loop.retryNow()
        h.expectNoSend()
    }

    @Test
    fun triggersDuringASendBecomeExactlyOneMoreSend() = loopTest { h ->
        val first = withTimeout(2_000) { h.sends.receive() }
        repeat(5) { h.loop.trigger() }
        h.expectNoSend() // one send at a time
        first.complete(Outcome.STORED)
        h.answer(Outcome.STORED)
        h.expectNoSend()
    }

    @Test
    fun nothingIsSentWhileOffAndTurningOffDropsAPendingRetry() = loopTest(retryMs = 100, enabled = false) { h ->
        h.loop.trigger()
        h.expectNoSend()
        h.enabled = true
        h.loop.reload()
        h.answer(Outcome.RETRY)
        h.enabled = false
        h.loop.reload()
        h.expectNoSend(forMs = 500)
    }
}
