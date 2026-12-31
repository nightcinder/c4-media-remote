package com.nightcinder.c4mediaremote.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * SettingsScreen cannot run in a plain JVM test. These checks guard the two stale-snapshot
 * fixes: room and lock follow the stored flow while the screen is open, and Save writes
 * the synced values (lock is not saved immediately by its switch).
 */
class SettingsScreenWiringTest {

    private val screen: String by lazy {
        val file = File("src/main/java/com/nightcinder/c4mediaremote/ui/SettingsScreen.kt")
        assertTrue("missing ${file.absolutePath}", file.isFile)
        file.readText()
    }

    @Test
    fun roomAndLockFollowTheStoredFlow() {
        assertTrue(
            screen.contains("LaunchedEffect(stored?.roomLocked) {\n        stored?.let { locked = it.roomLocked }"),
        )
        assertTrue(
            screen.contains("LaunchedEffect(stored?.activeRoom) {\n        stored?.let { room = it.activeRoom }"),
        )
        assertTrue(screen.contains("locked = s.roomLocked"))
        assertTrue(screen.contains("room = s.activeRoom"))
    }

    @Test
    fun lockSwitchAppliesOnSaveAndSaveWritesTheSyncedLockAndRoom() {
        assertFalse(
            "lock switch must not save immediately",
            screen.contains("repo.setRoomLocked("),
        )
        assertTrue(screen.contains("onCheckedChange = { locked = it }"))
        val save = screen.substringAfter("repo.save(").substringBefore("repo.saveToken")
        assertTrue("Save must write activeRoom", save.contains("activeRoom = room"))
        assertTrue("Save must write roomLocked", save.contains("roomLocked = locked"))
    }
}
