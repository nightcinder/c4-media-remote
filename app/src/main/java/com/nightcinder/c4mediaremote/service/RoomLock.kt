package com.nightcinder.c4mediaremote.service

import com.nightcinder.c4mediaremote.data.RoomLockStore
import kotlinx.coroutines.flow.collect

/**
 * The media card's view of the saved room-lock setting. [RoomLockStore] is the only source
 * of truth: [observe] mirrors every saved change into the card, and [toggle] writes through
 * the store so a tap can never toggle a stale cache.
 */
class RoomLock(private val store: RoomLockStore) {

    @Volatile var locked: Boolean = false
        private set

    val actionLabel: String
        get() = if (locked) "Unlock room" else "Lock room"

    fun subtitle(base: String): String = if (locked) "$base (locked)" else base

    /** Collects the saved setting and calls [onChanged] whenever the card needs republishing. */
    suspend fun observe(onChanged: () -> Unit) {
        store.roomLocked.collect { saved ->
            if (locked != saved) {
                locked = saved
                onChanged()
            }
        }
    }

    /** Toggles the saved setting atomically; the new value comes back through [observe]. */
    suspend fun toggle() {
        store.toggleRoomLock()
    }
}
