package com.nightcinder.c4mediaremote.data

import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.nightcinder.c4mediaremote.alarm.AlarmConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

enum class Room(val label: String) {
    UPSTAIRS("Upstairs"),
    DOWNSTAIRS("Downstairs");

    fun next(): Room = entries[(ordinal + 1) % entries.size]
}

data class AppSettings(
    val address: String = DEFAULT_ADDRESS,
    val port: Int = DEFAULT_PORT,
    val activeRoom: Room = Room.UPSTAIRS,
    val roomLocked: Boolean = false,
    /** When true the media card is always shown, even when nothing is playing. */
    val alwaysShowControls: Boolean = false,
    /** Wake light: send the phone's next alarm to a server. */
    val alarmEnabled: Boolean = false,
    val alarmAddress: String = "",
    val alarmPort: Int = DEFAULT_ALARM_PORT,
    /**
     * Fingerprint of the trusted certificate of each server; null means plain HTTP. Not part
     * of [SettingsRepository.save]: see [SettingsRepository.trust].
     */
    val pin: String? = null,
    val alarmPin: String? = null,
) {
    /** True when a controller address has been entered. */
    val hasAddress: Boolean get() = address.isNotBlank()

    companion object {
        const val DEFAULT_PORT = 8765
        const val DEFAULT_ALARM_PORT = 8733
        /** The servers' default TLS ports, for the hint only: the app never changes a port. */
        const val DEFAULT_TLS_PORT = 8767
        const val DEFAULT_ALARM_TLS_PORT = 8734
        /** Empty until the user enters the controller address. */
        const val DEFAULT_ADDRESS = ""
    }
}

/** The two servers the app talks to. */
enum class Server { BRIDGE, ALARM }

/**
 * The saved room-lock setting and the only operations that change it. Both the settings
 * screen and the media action write here, and every reader observes [roomLocked].
 */
interface RoomLockStore {
    val roomLocked: Flow<Boolean>
    suspend fun setRoomLocked(locked: Boolean)
    suspend fun toggleRoomLock()
}

private val Context.settingsStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * Non-secret settings live in DataStore. The bearer token and the wake light token live in
 * EncryptedSharedPreferences (AES256-GCM master key in the Android Keystore).
 */
class SettingsRepository private constructor(
    private val store: DataStore<Preferences>,
    private val appContext: Context?,
) : RoomLockStore {

    constructor(context: Context) : this(context.applicationContext.settingsStore, context.applicationContext)

    /** Test hook for the settings store; the token methods still need the Context constructor. */
    internal constructor(store: DataStore<Preferences>) : this(store, null)

    private val keyAddress = stringPreferencesKey("controller_address")
    private val keyPort = intPreferencesKey("controller_port")
    private val keyRoom = stringPreferencesKey("active_room")
    private val keyLock = booleanPreferencesKey("room_locked")
    private val keyAlwaysShow = booleanPreferencesKey("always_show_controls")
    private val keyAlarmEnabled = booleanPreferencesKey("alarm_enabled")
    private val keyAlarmAddress = stringPreferencesKey("alarm_address")
    private val keyAlarmPort = intPreferencesKey("alarm_port")
    private val keyHomeNetwork = stringPreferencesKey("home_network")
    private val keyPin = stringPreferencesKey("controller_pin")
    private val keyAlarmPin = stringPreferencesKey("alarm_pin")

    /** The saved home network (see HomeGate), or null when none is saved. Not part of [save]. */
    val homeNetwork: Flow<String?> = store.data.map { it[keyHomeNetwork] }

    val settings: Flow<AppSettings> = store.data.map { p ->
        AppSettings(
            address = p[keyAddress] ?: AppSettings.DEFAULT_ADDRESS,
            port = p[keyPort] ?: AppSettings.DEFAULT_PORT,
            activeRoom = p[keyRoom]?.let { name -> runCatching { Room.valueOf(name) }.getOrNull() }
                ?: Room.UPSTAIRS,
            roomLocked = p[keyLock] ?: false,
            alwaysShowControls = p[keyAlwaysShow] ?: false,
            alarmEnabled = p[keyAlarmEnabled] ?: false,
            alarmAddress = p[keyAlarmAddress].orEmpty(),
            alarmPort = p[keyAlarmPort] ?: AppSettings.DEFAULT_ALARM_PORT,
            pin = p[keyPin],
            alarmPin = p[keyAlarmPin],
        )
    }

    override val roomLocked: Flow<Boolean> = settings.map { it.roomLocked }

    /**
     * Saves the settings edited on the settings screen, including room lock and active room.
     * The screen keeps both in sync with [settings] while it is open, so an outside change
     * (for example a media-action lock toggle or room cycle) replaces an unsaved flip rather
     * than being overwritten by a stale snapshot on Save.
     */
    suspend fun save(settings: AppSettings) {
        store.edit { p ->
            p[keyAddress] = settings.address
            p[keyPort] = settings.port
            p[keyRoom] = settings.activeRoom.name
            p[keyLock] = settings.roomLocked
            p[keyAlwaysShow] = settings.alwaysShowControls
            p[keyAlarmEnabled] = settings.alarmEnabled
            p[keyAlarmAddress] = settings.alarmAddress
            p[keyAlarmPort] = settings.alarmPort
        }
    }

    /**
     * Trusts the certificate that [address]:[port] showed. The three are saved together, so
     * the pin and the port it needs take effect at the same moment.
     */
    suspend fun trust(server: Server, address: String, port: Int, pin: String) {
        store.edit { p ->
            when (server) {
                Server.BRIDGE -> {
                    p[keyAddress] = address
                    p[keyPort] = port
                    p[keyPin] = pin
                }
                Server.ALARM -> {
                    p[keyAlarmAddress] = address
                    p[keyAlarmPort] = port
                    p[keyAlarmPin] = pin
                }
            }
        }
    }

    suspend fun removePin(server: Server) {
        store.edit { it.remove(if (server == Server.BRIDGE) keyPin else keyAlarmPin) }
    }

    suspend fun loadHomeNetwork(): String? = homeNetwork.first()

    suspend fun saveHomeNetwork(id: String?) {
        store.edit { p -> if (id == null) p.remove(keyHomeNetwork) else p[keyHomeNetwork] = id }
    }

    suspend fun setActiveRoom(room: Room) {
        store.edit { it[keyRoom] = room.name }
    }

    override suspend fun setRoomLocked(locked: Boolean) {
        store.edit { it[keyLock] = locked }
    }

    override suspend fun toggleRoomLock() {
        store.edit { it[keyLock] = !(it[keyLock] ?: false) }
    }

    suspend fun loadToken(): String = withContext(Dispatchers.IO) {
        tokenPrefs.getString(KEY_TOKEN, "").orEmpty()
    }

    suspend fun saveToken(token: String) = withContext(Dispatchers.IO) {
        tokenPrefs.edit().putString(KEY_TOKEN, token).apply()
    }

    suspend fun loadAlarmToken(): String = withContext(Dispatchers.IO) {
        tokenPrefs.getString(KEY_ALARM_TOKEN, "").orEmpty()
    }

    suspend fun saveAlarmToken(token: String) = withContext(Dispatchers.IO) {
        tokenPrefs.edit().putString(KEY_ALARM_TOKEN, token).apply()
    }

    suspend fun loadAlarmConfig(): AlarmConfig {
        val s = settings.first()
        return AlarmConfig(s.alarmEnabled, s.alarmAddress, s.alarmPort, loadAlarmToken(), s.alarmPin)
    }

    private val tokenPrefs: SharedPreferences by lazy {
        val context = requireNotNull(appContext) { "token storage needs a Context" }
        val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        EncryptedSharedPreferences.create(
            TOKEN_PREFS_FILE,
            masterKeyAlias,
            context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private companion object {
        const val KEY_TOKEN = "bearer_token"
        const val KEY_ALARM_TOKEN = "alarm_token"
        const val TOKEN_PREFS_FILE = "secure_token_prefs"
    }
}
