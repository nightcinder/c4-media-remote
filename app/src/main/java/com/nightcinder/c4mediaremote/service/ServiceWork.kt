package com.nightcinder.c4mediaremote.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Runs the service's background calls and guards its state updates.
 *
 * Cancellation is never turned into a failure: a cancelled call rethrows
 * [CancellationException] instead of reaching a failure handler. Once [destroy] has run,
 * late results are dropped, and no result handler starts notification, session or
 * foreground work. [lock] is shared with the service's notification lock so teardown
 * cannot release the session while an update is inside the lock.
 */
class ServiceWork(
    private val scope: CoroutineScope,
    private val lock: Any = Any(),
) {
    @Volatile
    private var destroyed = false

    /** Marks the service destroyed and cancels its scope. Safe to call more than once. */
    fun destroy() {
        synchronized(lock) { destroyed = true }
        scope.cancel()
    }

    /** True after [destroy]. */
    fun isDestroyed(): Boolean = destroyed

    /** Launches [block], unless the service is already destroyed. */
    fun launch(block: suspend CoroutineScope.() -> Unit): Job = scope.launch {
        if (!isDestroyed()) block()
    }

    /**
     * Runs [block], turning ordinary failures into [Result.failure]. A
     * [CancellationException] is rethrown so cancellation stops the caller. After the
     * block returns, the current coroutine is checked again: a request that fails with
     * an IOException after the scope was cancelled is still surfaced as cancellation,
     * not reported as a normal failure.
     */
    suspend fun <T> catching(block: suspend () -> T): Result<T> {
        val result = try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    /** Like [catching], for calls that already return a [Result]. */
    suspend fun <T> guarded(block: suspend () -> Result<T>): Result<T> =
        catching(block).getOrElse { Result.failure(it) }

    /**
     * Runs one call and passes its result to [onResult]. If the service was destroyed
     * while the call was in flight, the result is dropped and [onResult] does not run.
     */
    suspend fun <T> runCall(
        call: suspend () -> Result<T>,
        onResult: suspend (Result<T>) -> Unit,
    ) {
        if (isDestroyed()) return
        val result = guarded(call)
        if (isDestroyed()) return
        onResult(result)
    }

    /** Like [runCall], in a new coroutine on the service scope. */
    fun <T> launchCall(
        call: suspend () -> Result<T>,
        onResult: suspend (Result<T>) -> Unit,
    ): Job = scope.launch {
        if (!isDestroyed()) runCall(call, onResult)
    }
}
