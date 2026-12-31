package com.nightcinder.c4mediaremote.service

import com.nightcinder.c4mediaremote.data.AppSettings
import com.nightcinder.c4mediaremote.data.Room
import com.nightcinder.c4mediaremote.net.ControllerClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The media-session custom actions, handled one at a time in tap order. */
enum class CustomAction { MUTE_TOGGLE, CYCLE_ROOM, LOCK_ROOM }

/** Which piece of published state a custom action changed. */
enum class ActionState { MUTE, ROOM, LOCK }

/** Version of the room and mute state captured before a status request starts. */
data class PollToken(val roomVersion: Long, val muteVersion: Long)

/** The subset of app settings the custom actions read and write. */
interface CustomActionStore {
    suspend fun load(): AppSettings
    suspend fun setActiveRoom(room: Room)
    suspend fun toggleRoomLock()
}

/**
 * Serializes custom actions and keeps older status polls from reverting them.
 *
 * All custom actions run on one worker, one at a time, so two quick Cycle room taps
 * alternate rooms and two quick Mute taps send mute then unmute. Mute and room state is
 * published to the UI optimistically as soon as the action starts and rolled back if
 * its command fails; a successful cycle also saves the new room in settings.
 *
 * A status poll takes a [PollToken] before its request. A poll's room or mute update is
 * ignored while a matching action is pending, and also when the version changed since
 * the request started. That drops responses from requests that were already in flight
 * when a local command changed the same state, even if the response arrives after the
 * command has finished.
 *
 * Callbacks and the coroutine scope are owned by the caller; [submit] is safe to call
 * from any thread.
 */
class CustomActionCoordinator(
    scope: CoroutineScope,
    private val client: suspend () -> ControllerClient,
    private val store: CustomActionStore,
    private val onStateChanged: (ActionState) -> Unit,
    private val onResult: (String, Result<*>) -> Unit,
    private val log: (String) -> Unit = {},
) {
    @Volatile var muted = false
        private set
    @Volatile var activeRoomName = ""
        private set
    @Volatile var roomLocked = false
        private set

    private val actions = Channel<CustomAction>(Channel.UNLIMITED)
    private val stateMutex = Mutex()
    private var roomVersion = 0L
    private var muteVersion = 0L
    private var pendingRoomOps = 0
    private var pendingMuteOps = 0

    init {
        scope.launch {
            for (action in actions) {
                try {
                    when (action) {
                        CustomAction.MUTE_TOGGLE -> toggleMute()
                        CustomAction.CYCLE_ROOM -> cycleRoom()
                        CustomAction.LOCK_ROOM -> toggleRoomLock()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Keep the worker alive so one failed action cannot wedge later taps.
                    log("custom action $action failed unexpectedly: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    /** Queues an action behind any custom action already running. Never drops the tap. */
    fun submit(action: CustomAction) {
        actions.trySend(action)
    }

    /** Captures the room and mute versions before a status request is sent. */
    suspend fun pollToken(): PollToken = stateMutex.withLock {
        PollToken(roomVersion = roomVersion, muteVersion = muteVersion)
    }

    /**
     * Applies the polled mute value unless a mute command was pending when the poll
     * started or finished, or has completed since [token] was taken.
     */
    suspend fun applyPolledMute(value: Boolean?, token: PollToken) {
        if (value == null) return
        stateMutex.withLock {
            if (pendingMuteOps > 0 || token.muteVersion != muteVersion) return@withLock
            muted = value
            muteVersion++
        }
    }

    /**
     * Applies the polled room name and saves it when it names a known room, unless a
     * room command was pending or completed after [token] was taken.
     */
    suspend fun applyPolledRoom(name: String, token: PollToken) {
        stateMutex.withLock {
            if (pendingRoomOps > 0 || token.roomVersion != roomVersion) return@withLock
            activeRoomName = name
            val room = Room.entries.firstOrNull { it.label.equals(name, ignoreCase = true) }
            if (room != null) {
                try {
                    if (store.load().activeRoom != room) store.setActiveRoom(room)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A settings write failure must not stop status polling.
                    log("room sync failed: ${e.javaClass.simpleName}")
                }
            }
            roomVersion++
        }
    }

    private suspend fun toggleMute() {
        val toMute = stateMutex.withLock {
            pendingMuteOps++
            muteVersion++
            val next = !muted
            muted = next
            next
        }
        notifyState(ActionState.MUTE)
        val result = guarded {
            val controller = client()
            if (toMute) controller.mute() else controller.unmute()
        }
        stateMutex.withLock {
            if (result.isFailure) muted = !toMute
            // Bump even on success: a poll that started while the command was in flight
            // must not overwrite the result with the state from before it ran.
            muteVersion++
            pendingMuteOps--
        }
        if (result.isFailure) notifyState(ActionState.MUTE)
        reportResult(if (toMute) "mute" else "unmute", result)
    }

    private suspend fun cycleRoom() {
        val start = stateMutex.withLock {
            val before = store.load()
            if (before.roomLocked) {
                log("cycle_room ignored: room is locked")
                null
            } else {
                val next = before.activeRoom.next()
                pendingRoomOps++
                roomVersion++
                val previousName = activeRoomName
                activeRoomName = next.label
                CycleStart(previousName = previousName, next = next)
            }
        } ?: return
        notifyState(ActionState.ROOM)
        val send = guarded { client().setActiveRoom(start.next) }
        var result = send
        stateMutex.withLock {
            if (result.isSuccess) {
                try {
                    store.setActiveRoom(start.next)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    result = Result.failure(e)
                }
            }
            if (result.isFailure) activeRoomName = start.previousName
            // Invalidate polls that started before or during the command, including
            // ones that read the bridge before it applied the change.
            roomVersion++
            pendingRoomOps--
        }
        if (result.isFailure) notifyState(ActionState.ROOM)
        reportResult("set_active_room", result)
    }

    private suspend fun toggleRoomLock() {
        store.toggleRoomLock()
        val locked = store.load().roomLocked
        stateMutex.withLock { roomLocked = locked }
        notifyState(ActionState.LOCK)
    }

    private fun notifyState(state: ActionState) {
        try {
            onStateChanged(state)
        } catch (e: Exception) {
            log("state callback failed: ${e.javaClass.simpleName}")
        }
    }

    private fun reportResult(name: String, result: Result<*>) {
        try {
            onResult(name, result)
        } catch (e: Exception) {
            log("result callback failed: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun <T> guarded(block: suspend () -> Result<T>): Result<T> =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    private data class CycleStart(val previousName: String, val next: Room)
}
