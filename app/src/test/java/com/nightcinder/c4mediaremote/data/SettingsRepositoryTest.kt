package com.nightcinder.c4mediaremote.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsRepositoryTest {

    private fun repositoryTest(block: suspend (SettingsRepository) -> Unit) = runBlocking {
        val file = File.createTempFile("c4-settings-test", ".preferences_pb").apply { delete() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        try {
            block(SettingsRepository(store))
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun settingsSaveWritesTheSyncedRoomLockAndActiveRoom() = repositoryTest { repo ->
        repo.setRoomLocked(true)
        repo.toggleRoomLock() // media action: locked -> unlocked
        assertFalse(repo.roomLocked.first())

        // The settings screen syncs its snapshot from the stored flow, so Save writes that value.
        repo.save(
            AppSettings(
                address = "192.168.1.2",
                roomLocked = true,
                activeRoom = Room.DOWNSTAIRS,
            ),
        )

        val saved = repo.settings.first()
        assertTrue("Save must write the synced room lock", saved.roomLocked)
        assertEquals(Room.DOWNSTAIRS, saved.activeRoom)
    }

    @Test
    fun settingsAndMediaActionShareOneSavedLockSetting() = repositoryTest { repo ->
        repo.setRoomLocked(true)
        assertTrue(repo.roomLocked.first())
        repo.toggleRoomLock()
        assertFalse(repo.roomLocked.first())
        repo.setRoomLocked(true)
        assertTrue(repo.settings.first().roomLocked)
    }
}
