package com.nightcinder.c4mediaremote.service

import com.nightcinder.c4mediaremote.data.AppSettings
import com.nightcinder.c4mediaremote.data.Room
import com.nightcinder.c4mediaremote.net.ControllerClient
import com.nightcinder.c4mediaremote.net.ControllerStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class CustomActionCoordinatorTest {

    private lateinit var scope: CoroutineScope
    private lateinit var controller: FakeController
    private lateinit var store: FakeStore
    private lateinit var coordinator: CustomActionCoordinator
    private val results = Channel<Pair<String, Result<*>>>(Channel.UNLIMITED)
    private val states = Channel<ActionState>(Channel.UNLIMITED)

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        controller = FakeController()
        store = FakeStore(AppSettings(activeRoom = Room.UPSTAIRS, roomLocked = false))
        coordinator = CustomActionCoordinator(
            scope = scope,
            client = { controller },
            store = store,
            onStateChanged = { states.trySend(it) },
            onResult = { name, result -> results.trySend(name to result) },
            log = {},
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun twoOverlappingCycleTapsAlternateAndEndUpstairs() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Result<Unit>>()
        controller.onSetActiveRoom = { room ->
            if (room == Room.DOWNSTAIRS && !firstStarted.isCompleted) {
                firstStarted.complete(Unit)
                releaseFirst.await()
            } else {
                Result.success(Unit)
            }
        }
        coordinator.submit(CustomAction.CYCLE_ROOM)
        coordinator.submit(CustomAction.CYCLE_ROOM)
        withTimeout(5_000) { firstStarted.await() }
        // The second tap waits for the first instead of reading Upstairs again.
        assertEquals(listOf("room:Downstairs"), controller.calls)
        releaseFirst.complete(Result.success(Unit))

        val first = nextResult()
        val second = nextResult()
        assertEquals("set_active_room", first.first)
        assertEquals("set_active_room", second.first)
        assertTrue(first.second.isSuccess)
        assertTrue(second.second.isSuccess)
        assertEquals(listOf("room:Downstairs", "room:Upstairs"), controller.calls)
        assertEquals(Room.UPSTAIRS, store.current.activeRoom)
        assertEquals("Upstairs", coordinator.activeRoomName)
    }

    @Test
    fun stalePollStartedBeforeSuccessfulCycleDoesNotRevertRoom() = runBlocking {
        coordinator.applyPolledRoom("Upstairs", coordinator.pollToken())
        val staleToken = coordinator.pollToken()
        coordinator.submit(CustomAction.CYCLE_ROOM)
        assertTrue(nextResult().second.isSuccess)
        assertEquals("Downstairs", coordinator.activeRoomName)
        assertEquals(Room.DOWNSTAIRS, store.current.activeRoom)

        coordinator.applyPolledRoom("Upstairs", staleToken)
        assertEquals("Downstairs", coordinator.activeRoomName)
        assertEquals(Room.DOWNSTAIRS, store.current.activeRoom)
    }

    @Test
    fun pollDuringCycleIsIgnoredBeforeAndAfterSuccess() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Result<Unit>>()
        controller.onSetActiveRoom = {
            started.complete(Unit)
            release.await()
        }
        val beforeToken = coordinator.pollToken()
        coordinator.submit(CustomAction.CYCLE_ROOM)
        withTimeout(5_000) { started.await() }
        val duringToken = coordinator.pollToken()

        coordinator.applyPolledRoom("Upstairs", beforeToken)
        coordinator.applyPolledRoom("Upstairs", duringToken)
        assertEquals("Downstairs", coordinator.activeRoomName)
        assertEquals(Room.UPSTAIRS, store.current.activeRoom)

        release.complete(Result.success(Unit))
        assertTrue(nextResult().second.isSuccess)
        coordinator.applyPolledRoom("Upstairs", beforeToken)
        coordinator.applyPolledRoom("Upstairs", duringToken)
        assertEquals("Downstairs", coordinator.activeRoomName)
        assertEquals(Room.DOWNSTAIRS, store.current.activeRoom)
    }

    @Test
    fun freshPollAfterCycleStillCopiesAnotherRemoteChange() = runBlocking {
        coordinator.submit(CustomAction.CYCLE_ROOM)
        assertTrue(nextResult().second.isSuccess)
        coordinator.applyPolledRoom("Upstairs", coordinator.pollToken())
        assertEquals("Upstairs", coordinator.activeRoomName)
        assertEquals(Room.UPSTAIRS, store.current.activeRoom)
    }

    @Test
    fun unknownPolledRoomUpdatesNameWithoutOverwritingSavedRoom() = runBlocking {
        coordinator.applyPolledRoom("Living Room", coordinator.pollToken())
        assertEquals("Living Room", coordinator.activeRoomName)
        assertEquals(Room.UPSTAIRS, store.current.activeRoom)
    }

    @Test
    fun twoOverlappingMuteTapsSendMuteThenUnmute() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Result<Unit>>()
        controller.onMute = {
            firstStarted.complete(Unit)
            releaseFirst.await()
        }
        coordinator.submit(CustomAction.MUTE_TOGGLE)
        coordinator.submit(CustomAction.MUTE_TOGGLE)
        withTimeout(5_000) { firstStarted.await() }
        assertEquals(listOf("mute"), controller.calls)
        assertTrue(coordinator.muted)
        releaseFirst.complete(Result.success(Unit))

        assertEquals("mute", nextResult().first)
        assertEquals("unmute", nextResult().first)
        assertEquals(listOf("mute", "unmute"), controller.calls)
        assertFalse(coordinator.muted)
    }

    @Test
    fun stalePollDoesNotOverwriteMute() = runBlocking {
        val staleToken = coordinator.pollToken()
        coordinator.submit(CustomAction.MUTE_TOGGLE)
        assertTrue(nextResult().second.isSuccess)
        assertTrue(coordinator.muted)

        coordinator.applyPolledMute(false, staleToken)
        assertTrue(coordinator.muted)
        coordinator.applyPolledMute(null, coordinator.pollToken())
        assertTrue(coordinator.muted)
    }

    @Test
    fun pollDuringMuteIsIgnoredBeforeAndAfterSuccess() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Result<Unit>>()
        controller.onMute = {
            started.complete(Unit)
            release.await()
        }
        val beforeToken = coordinator.pollToken()
        coordinator.submit(CustomAction.MUTE_TOGGLE)
        withTimeout(5_000) { started.await() }
        val duringToken = coordinator.pollToken()

        coordinator.applyPolledMute(false, beforeToken)
        coordinator.applyPolledMute(false, duringToken)
        assertTrue(coordinator.muted)

        release.complete(Result.success(Unit))
        assertTrue(nextResult().second.isSuccess)
        coordinator.applyPolledMute(false, beforeToken)
        coordinator.applyPolledMute(false, duringToken)
        assertTrue(coordinator.muted)
    }

    @Test
    fun overlappingMuteTapsWithFirstFailureRollBackBeforeSecondRuns() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Result<Unit>>()
        controller.onMute = {
            if (!firstStarted.isCompleted) {
                firstStarted.complete(Unit)
                releaseFirst.await()
            } else {
                Result.success(Unit)
            }
        }
        coordinator.submit(CustomAction.MUTE_TOGGLE)
        coordinator.submit(CustomAction.MUTE_TOGGLE)
        withTimeout(5_000) { firstStarted.await() }
        releaseFirst.complete(Result.failure(IOException("offline")))

        val first = nextResult()
        val second = nextResult()
        assertEquals("mute", first.first)
        assertTrue(first.second.isFailure)
        assertEquals("mute", second.first)
        assertTrue(second.second.isSuccess)
        assertTrue(coordinator.muted)
        assertEquals(listOf("mute", "mute"), controller.calls)
    }

    @Test
    fun failedUnmuteRestoresMuted() = runBlocking {
        coordinator.submit(CustomAction.MUTE_TOGGLE)
        assertTrue(nextResult().second.isSuccess)
        assertTrue(coordinator.muted)
        controller.onUnmute = { Result.failure(IOException("offline")) }

        coordinator.submit(CustomAction.MUTE_TOGGLE)
        val result = nextResult()
        assertEquals("unmute", result.first)
        assertTrue(result.second.isFailure)
        assertTrue(coordinator.muted)
        assertEquals(listOf("mute", "unmute"), controller.calls)
    }

    @Test
    fun cycleAndMuteAreSerialized() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Result<Unit>>()
        controller.onSetActiveRoom = {
            started.complete(Unit)
            release.await()
        }
        coordinator.submit(CustomAction.CYCLE_ROOM)
        coordinator.submit(CustomAction.MUTE_TOGGLE)
        withTimeout(5_000) { started.await() }
        assertEquals(listOf("room:Downstairs"), controller.calls)
        release.complete(Result.success(Unit))

        assertEquals("set_active_room", nextResult().first)
        assertEquals("mute", nextResult().first)
        assertEquals(listOf("room:Downstairs", "mute"), controller.calls)
    }

    @Test
    fun stalePollAfterFailedCycleIsIgnoredAndFreshPollApplies() = runBlocking {
        coordinator.applyPolledRoom("Upstairs", coordinator.pollToken())
        val staleToken = coordinator.pollToken()
        controller.onSetActiveRoom = { Result.failure(IOException("offline")) }
        coordinator.submit(CustomAction.CYCLE_ROOM)

        val result = nextResult()
        assertEquals("set_active_room", result.first)
        assertTrue(result.second.isFailure)
        assertEquals("Upstairs", coordinator.activeRoomName)
        assertEquals(Room.UPSTAIRS, store.current.activeRoom)
        // User commands are not retried automatically.
        assertEquals(listOf("room:Downstairs"), controller.calls)

        coordinator.applyPolledRoom("Downstairs", staleToken)
        assertEquals("Upstairs", coordinator.activeRoomName)
        assertEquals(Room.UPSTAIRS, store.current.activeRoom)

        coordinator.applyPolledRoom("Downstairs", coordinator.pollToken())
        assertEquals("Downstairs", coordinator.activeRoomName)
        assertEquals(Room.DOWNSTAIRS, store.current.activeRoom)
    }

    @Test
    fun cycleTransientFailureThenNextTapSucceeds() = runBlocking {
        coordinator.applyPolledRoom("Upstairs", coordinator.pollToken())
        var attempts = 0
        controller.onSetActiveRoom = { room ->
            attempts++
            if (room == Room.DOWNSTAIRS && attempts == 1) {
                Result.failure(IOException("offline"))
            } else {
                Result.success(Unit)
            }
        }
        coordinator.submit(CustomAction.CYCLE_ROOM)
        assertTrue(nextResult().second.isFailure)
        assertEquals("Upstairs", coordinator.activeRoomName)
        assertEquals(Room.UPSTAIRS, store.current.activeRoom)

        coordinator.submit(CustomAction.CYCLE_ROOM)
        assertTrue(nextResult().second.isSuccess)
        assertEquals("Downstairs", coordinator.activeRoomName)
        assertEquals(Room.DOWNSTAIRS, store.current.activeRoom)
        assertEquals(listOf("room:Downstairs", "room:Downstairs"), controller.calls)
    }

    @Test
    fun lockedRoomSkipsCycleWithoutDroppingLaterActions() = runBlocking {
        store.current = AppSettings(activeRoom = Room.UPSTAIRS, roomLocked = true)
        coordinator.submit(CustomAction.CYCLE_ROOM)
        coordinator.submit(CustomAction.MUTE_TOGGLE)

        val result = nextResult()
        assertEquals("mute", result.first)
        assertTrue(result.second.isSuccess)
        assertTrue(controller.calls.none { it.startsWith("room:") })
        assertEquals(Room.UPSTAIRS, store.current.activeRoom)
    }

    @Test
    fun lockWaitsForInFlightCycleAndStopsTheNextCycle() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Result<Unit>>()
        controller.onSetActiveRoom = {
            started.complete(Unit)
            release.await()
        }
        coordinator.submit(CustomAction.CYCLE_ROOM)
        coordinator.submit(CustomAction.LOCK_ROOM)
        coordinator.submit(CustomAction.CYCLE_ROOM)
        withTimeout(5_000) { started.await() }
        assertFalse(store.current.roomLocked)
        release.complete(Result.success(Unit))

        assertEquals("set_active_room", nextResult().first)
        coordinator.submit(CustomAction.MUTE_TOGGLE)
        assertEquals("mute", nextResult().first)
        assertEquals(ActionState.ROOM, nextState())
        assertEquals(ActionState.LOCK, nextState())
        assertEquals(ActionState.MUTE, nextState())
        assertTrue(store.current.roomLocked)
        assertTrue(coordinator.roomLocked)
        assertEquals("Downstairs", coordinator.activeRoomName)
        assertEquals(Room.DOWNSTAIRS, store.current.activeRoom)
        assertEquals(listOf("room:Downstairs", "mute"), controller.calls)
    }

    private suspend fun nextResult(): Pair<String, Result<*>> =
        withTimeout(5_000) { results.receive() }

    private suspend fun nextState(): ActionState =
        withTimeout(5_000) { states.receive() }

    private class FakeStore(initial: AppSettings) : CustomActionStore {
        @Volatile var current: AppSettings = initial

        override suspend fun load(): AppSettings = current

        override suspend fun setActiveRoom(room: Room) {
            current = current.copy(activeRoom = room)
        }

        override suspend fun toggleRoomLock() {
            current = current.copy(roomLocked = !current.roomLocked)
        }
    }

    private class FakeController : ControllerClient {
        private val lock = Any()
        private val recorded = mutableListOf<String>()

        var onSetActiveRoom: suspend (Room) -> Result<Unit> = { Result.success(Unit) }
        var onMute: suspend () -> Result<Unit> = { Result.success(Unit) }
        var onUnmute: suspend () -> Result<Unit> = { Result.success(Unit) }
        var onStatus: suspend () -> Result<ControllerStatus> = { Result.success(emptyStatus()) }

        val calls: List<String>
            get() = synchronized(lock) { recorded.toList() }

        private fun record(call: String) {
            synchronized(lock) { recorded += call }
        }

        override suspend fun play(): Result<Unit> {
            record("play")
            return Result.success(Unit)
        }

        override suspend fun pause(): Result<Unit> {
            record("pause")
            return Result.success(Unit)
        }

        override suspend fun toggle(): Result<Unit> {
            record("toggle")
            return Result.success(Unit)
        }

        override suspend fun next(): Result<Unit> {
            record("next")
            return Result.success(Unit)
        }

        override suspend fun prev(): Result<Unit> {
            record("prev")
            return Result.success(Unit)
        }

        override suspend fun mute(): Result<Unit> {
            record("mute")
            return onMute()
        }

        override suspend fun unmute(): Result<Unit> {
            record("unmute")
            return onUnmute()
        }

        override suspend fun volumeUp(): Result<Unit> {
            record("volume_up")
            return Result.success(Unit)
        }

        override suspend fun volumeDown(): Result<Unit> {
            record("volume_down")
            return Result.success(Unit)
        }

        override suspend fun volumeSet(level: Int): Result<Unit> {
            record("volume_set:$level")
            return Result.success(Unit)
        }

        override suspend fun setActiveRoom(room: Room): Result<Unit> {
            record("room:${room.label}")
            return onSetActiveRoom(room)
        }

        override suspend fun status(): Result<ControllerStatus> {
            record("status")
            return onStatus()
        }

        private companion object {
            fun emptyStatus() = ControllerStatus(
                ok = true,
                version = "test",
                activeRoom = "Upstairs",
                nowPlaying = "",
                lockRoom = "",
            )
        }
    }
}
