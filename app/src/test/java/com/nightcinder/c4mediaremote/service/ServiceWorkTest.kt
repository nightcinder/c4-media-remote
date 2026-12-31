package com.nightcinder.c4mediaremote.service

import com.nightcinder.c4mediaremote.net.ControllerStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

class ServiceWorkTest {

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun status() = ControllerStatus(
        ok = true,
        version = "test",
        activeRoom = "Upstairs",
        nowPlaying = "test",
        lockRoom = "",
        npTitle = "Song",
    )

    @Test
    fun aLateResultAfterDestroyDoesNotUpdateNotificationSessionOrForeground() = runBlocking {
        val work = ServiceWork(newScope())
        val effects = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        var resume: ((Result<Unit>) -> Unit)? = null
        val job = work.launchCall(
            call = {
                started.complete(Unit)
                // A plain suspendCoroutine ignores cancellation, so the test can resume
                // the request after destroy and check that its late result is dropped.
                suspendCoroutine<Result<Unit>> { cont ->
                    resume = { result -> cont.resume(result) }
                }
            },
            onResult = {
                effects += "notification"
                effects += "session"
                effects += "foreground"
            },
        )
        started.await()
        work.destroy()
        resume!!(Result.success(Unit))
        job.join()
        assertTrue("updates after destroy: $effects", effects.isEmpty())
    }

    @Test
    fun aPollResumedAfterDestroySkipsStateAndRefreshWork() = runBlocking {
        val work = ServiceWork(newScope())
        val effects = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        var resume: ((Result<ControllerStatus>) -> Unit)? = null
        val job = work.launch {
            work.runCall(
                call = {
                    started.complete(Unit)
                    suspendCoroutine<Result<ControllerStatus>> { cont ->
                        resume = { result -> cont.resume(result) }
                    }
                },
                onResult = { result ->
                    result.onSuccess {
                        effects += "metadata"
                        effects += "notification"
                        effects += "session"
                        effects += "foreground"
                    }
                },
            )
            if (work.isDestroyed()) return@launch
            effects += "refresh"
        }
        started.await()
        work.destroy()
        resume!!(Result.success(status()))
        job.join()
        assertTrue("poll work after destroy: $effects", effects.isEmpty())
    }

    @Test
    fun aCancelledRequestIsNotTurnedIntoAFailure() = runBlocking {
        val scope = newScope()
        val work = ServiceWork(scope)
        val failures = mutableListOf<Throwable>()
        val cancellations = mutableListOf<CancellationException>()
        val started = CompletableDeferred<Unit>()
        val job = scope.launch {
            try {
                work.runCall<Unit>(
                    call = {
                        started.complete(Unit)
                        awaitCancellation()
                    },
                    onResult = { result -> failures += result.exceptionOrNull()!! },
                )
            } catch (e: CancellationException) {
                cancellations += e
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue("cancellation was swallowed", cancellations.isNotEmpty())
        assertTrue("cancellation reached failure handler: $failures", failures.isEmpty())
    }

    @Test
    fun catchingRethrowsCancellationAndReportsOrdinaryFailures() = runBlocking {
        val work = ServiceWork(newScope())
        val cancellation = runCatching {
            work.catching { throw CancellationException("stop") }
        }.exceptionOrNull()
        assertTrue("expected cancellation, got $cancellation", cancellation is CancellationException)

        val failure = work.catching { throw IOException("unreachable") }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertTrue(work.catching { true }.getOrDefault(false))
    }

    @Test
    fun aFailureReturnedByAClientIsStillReportedWhileAlive() = runBlocking {
        val work = ServiceWork(newScope())
        var reported: Result<Unit>? = null
        work.launchCall(
            call = { Result.failure(IOException("boom")) },
            onResult = { result -> reported = result },
        ).join()
        assertTrue(reported?.exceptionOrNull() is IOException)

        reported = null
        work.launchCall(
            call = { throw IOException("thrown") },
            onResult = { result -> reported = result },
        ).join()
        assertTrue(reported?.exceptionOrNull() is IOException)
    }

    @Test
    fun workStartedAfterDestroyDoesNotRun() = runBlocking {
        val scope = newScope()
        val work = ServiceWork(scope)
        work.destroy()
        var ran = false
        var resultRan = false
        work.launch { ran = true }.join()
        work.launchCall(
            call = { ran = true; Result.success(Unit) },
            onResult = { resultRan = true },
        ).join()
        work.runCall(
            call = { ran = true; Result.success(Unit) },
            onResult = { resultRan = true },
        )
        assertFalse("body ran after destroy", ran)
        assertFalse("result handler ran after destroy", resultRan)
    }

    @Test
    fun destroyIsSafeToCallTwice() = runBlocking {
        val scope = newScope()
        val work = ServiceWork(scope)
        work.destroy()
        work.destroy()
        assertTrue(work.isDestroyed())
        assertTrue(work.guarded { Result.success(Unit) }.isSuccess)
    }

    @Test
    fun aRequestThatFailsWithIoExceptionAfterDestroySurfacesAsCancellation() = runBlocking {
        aRequestCompletedAfterDestroySurfacesAsCancellation(failWithIo = true)
    }

    @Test
    fun aRequestThatSucceedsAfterDestroySurfacesAsCancellation() = runBlocking {
        aRequestCompletedAfterDestroySurfacesAsCancellation(failWithIo = false)
    }

    private suspend fun aRequestCompletedAfterDestroySurfacesAsCancellation(failWithIo: Boolean) {
        for (useGuarded in listOf(false, true)) {
            val scope = newScope()
            val work = ServiceWork(scope)
            val started = CompletableDeferred<Unit>()
            var complete: (() -> Unit)? = null
            var caught: Throwable? = null
            val job = scope.launch {
                try {
                    if (useGuarded) {
                        work.guarded {
                            started.complete(Unit)
                            suspendCoroutine { cont ->
                                complete = {
                                    if (failWithIo) {
                                        cont.resumeWithException(IOException("socket closed"))
                                    } else {
                                        cont.resume(Result.success(Unit))
                                    }
                                }
                            }
                        }
                    } else {
                        work.catching {
                            started.complete(Unit)
                            suspendCoroutine { cont ->
                                complete = {
                                    if (failWithIo) {
                                        cont.resumeWithException(IOException("socket closed"))
                                    } else {
                                        cont.resume(Unit)
                                    }
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    caught = e
                } catch (e: Throwable) {
                    caught = e
                }
            }
            started.await()
            work.destroy()
            complete!!()
            job.join()
            assertTrue(
                "guarded=$useGuarded failWithIo=$failWithIo: expected cancellation, got $caught",
                caught is CancellationException,
            )
        }
    }
}
