package com.nightcinder.c4mediaremote.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
    fun settingsSaveDoesNotRevertAMediaActionLockToggle() = repositoryTest { repo ->
        repo.setRoomLocked(true)
        repo.toggleRoomLock() // media action: locked -> unlocked
        assertFalse(repo.roomLocked.first())

        // The settings screen's form snapshot may still say locked=true; Save must not write it.
        repo.save(AppSettings(address = "192.168.1.2", roomLocked = true))

        assertFalse("Save must not overwrite room lock", repo.settings.first().roomLocked)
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
