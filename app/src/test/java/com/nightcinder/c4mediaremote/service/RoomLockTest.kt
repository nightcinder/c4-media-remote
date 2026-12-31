package com.nightcinder.c4mediaremote.service

import com.nightcinder.c4mediaremote.data.RoomLockStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomLockTest {

    private class FakeRoomLockStore(initial: Boolean) : RoomLockStore {
        private val saved = MutableStateFlow(initial)
        override val roomLocked: Flow<Boolean> = saved
        override suspend fun setRoomLocked(locked: Boolean) {
            saved.value = locked
        }
        override suspend fun toggleRoomLock() {
            saved.value = !saved.value
        }
    }

    /** Starts observing and completes the i-th deferred on the i-th card-changing emission. */
    private fun CoroutineScope.observe(lock: RoomLock, vararg changes: CompletableDeferred<Unit>): Job {
        var index = 0
        return launch {
            lock.observe {
                if (index < changes.size) changes[index++].complete(Unit)
            }
        }
    }

    @Test
    fun savedLockedSettingDrivesLabelAndSubtitle() = runBlocking {
        val store = FakeRoomLockStore(initial = true)
        val lock = RoomLock(store)
        val initialChange = CompletableDeferred<Unit>()
        val job = observe(lock, initialChange)

        withTimeout(2_000) { initialChange.await() }
        assertTrue(lock.locked)
        assertEquals("Unlock room", lock.actionLabel)
        assertTrue(lock.subtitle("Room: Upstairs").endsWith(" (locked)"))
        job.cancelAndJoin()
    }

    @Test
    fun oneActionTapTogglesTheSavedSettingAndUpdatesTheCard() = runBlocking {
        val store = FakeRoomLockStore(initial = true)
        val lock = RoomLock(store)
        val initialChange = CompletableDeferred<Unit>()
        val toggleChange = CompletableDeferred<Unit>()
        val job = observe(lock, initialChange, toggleChange)

        withTimeout(2_000) { initialChange.await() }
        lock.toggle()
        withTimeout(2_000) { toggleChange.await() }

        assertFalse(store.roomLocked.first())
        assertFalse(lock.locked)
        assertEquals("Lock room", lock.actionLabel)
        assertFalse(lock.subtitle("Room: Upstairs").contains("(locked)"))
        job.cancelAndJoin()
    }

    @Test
    fun changingTheSettingFromSettingsUpdatesTheCard() = runBlocking {
        val store = FakeRoomLockStore(initial = true)
        val lock = RoomLock(store)
        val initialChange = CompletableDeferred<Unit>()
        val settingsChange = CompletableDeferred<Unit>()
        val job = observe(lock, initialChange, settingsChange)

        withTimeout(2_000) { initialChange.await() }
        store.setRoomLocked(false)
        withTimeout(2_000) { settingsChange.await() }

        assertFalse(lock.locked)
        assertEquals("Lock room", lock.actionLabel)
        assertFalse(lock.subtitle("Room: Upstairs").contains("(locked)"))
        job.cancelAndJoin()
    }
}
