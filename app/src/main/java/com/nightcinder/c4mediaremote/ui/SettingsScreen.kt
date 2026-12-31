package com.nightcinder.c4mediaremote.ui

import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.nightcinder.c4mediaremote.alarm.AlarmState
import com.nightcinder.c4mediaremote.alarm.AlarmStatus
import com.nightcinder.c4mediaremote.data.AppSettings
import com.nightcinder.c4mediaremote.data.Room
import com.nightcinder.c4mediaremote.data.Server
import com.nightcinder.c4mediaremote.data.SettingsRepository
import com.nightcinder.c4mediaremote.net.HomeGate
import com.nightcinder.c4mediaremote.net.HttpControllerClient
import com.nightcinder.c4mediaremote.net.fetchFingerprint
import com.nightcinder.c4mediaremote.net.groupedFingerprint
import com.nightcinder.c4mediaremote.net.homeGate
import com.nightcinder.c4mediaremote.net.sameFingerprint
import com.nightcinder.c4mediaremote.net.serverUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

@Composable
fun SettingsScreen(
    repo: SettingsRepository,
    onStartSession: () -> Unit,
    onAlarmSettingsSaved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    var port by remember { mutableStateOf(AppSettings.DEFAULT_PORT.toString()) }
    var token by remember { mutableStateOf("") }
    var room by remember { mutableStateOf(Room.UPSTAIRS) }
    var locked by remember { mutableStateOf(false) }
    var alwaysOn by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf("") }
    var alarmEnabled by remember { mutableStateOf(false) }
    var alarmAddress by remember { mutableStateOf("") }
    var alarmPort by remember { mutableStateOf(AppSettings.DEFAULT_ALARM_PORT.toString()) }
    var alarmToken by remember { mutableStateOf("") }
    var savedAlarmEnabled by remember { mutableStateOf(false) }
    val alarmStatus by AlarmState.status.collectAsState()
    val context = LocalContext.current
    val gate = remember { homeGate(context, repo::loadHomeNetwork) }
    val home by repo.homeNetwork.collectAsState(initial = null)
    var homeMessage by remember { mutableStateOf("") }
    // The stored settings, for the pins and for keeping room and lock in sync with
    // changes made outside this screen (media actions, Trust, Remove).
    val stored by repo.settings.collectAsState(initial = null)

    // An outside change replaces an unsaved flip so Save cannot write back a stale value.
    LaunchedEffect(stored?.roomLocked) {
        stored?.let { locked = it.roomLocked }
    }
    LaunchedEffect(stored?.activeRoom) {
        stored?.let { room = it.activeRoom }
    }

    LaunchedEffect(Unit) {
        val s = repo.settings.first()
        address = s.address
        port = s.port.toString()
        room = s.activeRoom
        locked = s.roomLocked
        alwaysOn = s.alwaysShowControls
        token = repo.loadToken()
        alarmEnabled = s.alarmEnabled
        savedAlarmEnabled = s.alarmEnabled
        alarmAddress = s.alarmAddress
        alarmPort = s.alarmPort.toString()
        alarmToken = repo.loadAlarmToken()
        loaded = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Controller settings", style = MaterialTheme.typography.titleLarge)

        OutlinedTextField(
            value = address,
            onValueChange = { address = it },
            label = { Text("Controller address (IP or host)") },
            singleLine = true,
            isError = loaded && address.isBlank(),
            supportingText = {
                if (loaded && address.isBlank()) Text("Required: enter the controller address")
            },
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = port,
            onValueChange = { port = it.filter(Char::isDigit).take(5) },
            label = { Text("Port") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            label = { Text("Bearer token") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )

        CertificateSection(
            repo = repo,
            server = Server.BRIDGE,
            gate = gate,
            enabled = loaded && stored != null,
            address = address.trim(),
            port = port.toIntOrNull()?.takeIf { it in 1..65535 },
            pin = stored?.pin,
            tlsPort = AppSettings.DEFAULT_TLS_PORT,
            compareWith = "TLS Fingerprint in the bridge driver's properties in Composer",
            onChanged = {},
        )

        Text("Active room", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Room.entries.forEach { r ->
                FilterChip(
                    selected = room == r,
                    onClick = { room = r },
                    label = { Text(r.label) },
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = locked,
                enabled = loaded && stored != null,
                onCheckedChange = { locked = it },
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("Lock room")
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = alwaysOn, onCheckedChange = { alwaysOn = it })
            Spacer(modifier = Modifier.width(8.dp))
            Text("Always show controls")
        }

        Text("Wake light", style = MaterialTheme.typography.titleLarge)

        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = alarmEnabled, onCheckedChange = { alarmEnabled = it })
            Spacer(modifier = Modifier.width(8.dp))
            Text("Send next alarm")
        }

        OutlinedTextField(
            value = alarmAddress,
            onValueChange = { alarmAddress = it },
            label = { Text("Server address (IP or host)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = alarmPort,
            onValueChange = { alarmPort = it.filter(Char::isDigit).take(5) },
            label = { Text("Port") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = alarmToken,
            onValueChange = { alarmToken = it },
            label = { Text("Token") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )

        if (loaded) Text(alarmStatusText(context, alarmStatus, savedAlarmEnabled))

        CertificateSection(
            repo = repo,
            server = Server.ALARM,
            gate = gate,
            enabled = loaded && stored != null,
            address = alarmAddress.trim(),
            port = alarmPort.toIntOrNull()?.takeIf { it in 1..65535 },
            pin = stored?.alarmPin,
            tlsPort = AppSettings.DEFAULT_ALARM_TLS_PORT,
            compareWith = "the fingerprint on the wake light server's status page",
            onChanged = { if (savedAlarmEnabled) onAlarmSettingsSaved() },
        )

        Button(
            enabled = loaded,
            onClick = {
                scope.launch {
                    val parsedPort = port.toIntOrNull()?.takeIf { it in 1..65535 }
                        ?: AppSettings.DEFAULT_PORT
                    val parsedAlarmPort = alarmPort.toIntOrNull()?.takeIf { it in 1..65535 }
                        ?: AppSettings.DEFAULT_ALARM_PORT
                    val alarmWasEnabled = repo.settings.first().alarmEnabled
                    repo.save(
                        AppSettings(
                            address = address.trim(),
                            port = parsedPort,
                            activeRoom = room,
                            roomLocked = locked,
                            alwaysShowControls = alwaysOn,
                            alarmEnabled = alarmEnabled,
                            alarmAddress = alarmAddress.trim(),
                            alarmPort = parsedAlarmPort,
                        ),
                    )
                    repo.saveToken(token.trim())
                    repo.saveAlarmToken(alarmToken.trim())
                    savedAlarmEnabled = alarmEnabled
                    if (alarmEnabled || alarmWasEnabled) onAlarmSettingsSaved()
                    message = "Saved"
                }
            },
        ) { Text("Save") }

        Text("Home network", style = MaterialTheme.typography.titleLarge)

        if (loaded) {
            Text(
                home?.let { "Tokens and the next alarm are sent only on this Wi-Fi: $it" }
                    ?: "Not set. Tokens and the next alarm are sent on any network.",
            )
        }

        Button(
            enabled = loaded,
            onClick = {
                scope.launch {
                    val id = gate.currentId()
                    if (id == null) {
                        homeMessage = "Not saved. Connect to the home Wi-Fi first. " +
                            "Its router must give the phone a domain name of its own."
                    } else {
                        repo.saveHomeNetwork(id)
                        homeMessage = ""
                        if (savedAlarmEnabled) onAlarmSettingsSaved()
                    }
                }
            },
        ) { Text("This Wi-Fi is home") }

        if (home != null) {
            Button(
                onClick = {
                    scope.launch {
                        repo.saveHomeNetwork(null)
                        homeMessage = ""
                        if (savedAlarmEnabled) onAlarmSettingsSaved()
                    }
                },
            ) { Text("Forget home network") }
        }

        if (homeMessage.isNotEmpty()) Text(homeMessage)

        Button(
            enabled = loaded && !testing && address.isNotBlank(),
            onClick = {
                testing = true
                testResult = "Testing..."
                scope.launch {
                    val parsedPort = port.toIntOrNull()?.takeIf { it in 1..65535 }
                        ?: AppSettings.DEFAULT_PORT
                    val pin = repo.settings.first().pin
                    val client = HttpControllerClient(
                        serverUrl(address.trim(), parsedPort, pin),
                        token.trim(),
                        gate::opener,
                        pin,
                    )
                    testResult = client.status().fold(
                        onSuccess = { s ->
                            buildString {
                                append("Connected. Version ${s.version}, active room ")
                                append(s.activeRoom.ifBlank { "unknown" })
                                s.volume?.let { append(", volume $it") }
                                s.muted?.let { append(", ${if (it) "muted" else "unmuted"}") }
                                s.power?.let { if (!it) append(", powered off") }
                                s.source?.let { append(", source $it") }
                                s.npTitle?.let { t ->
                                    append("\nNow playing: $t")
                                    s.npArtist?.let { append(" by $it") }
                                    s.npApp?.let { append(" (${it})") }
                                }
                            }
                        },
                        onFailure = { e -> "Failed: ${e.message ?: e.javaClass.simpleName}" },
                    )
                    testing = false
                }
            },
        ) { Text("Test connection") }

        if (testResult.isNotEmpty()) Text(testResult)

        Button(onClick = onStartSession) { Text("Start media session") }

        if (message.isNotEmpty()) Text(message)
    }
}

/**
 * The pinned certificate of one server: get it, compare it, trust it. A fingerprint that is
 * not trusted yet is dropped as soon as [address] or [port] changes.
 */
@Composable
private fun CertificateSection(
    repo: SettingsRepository,
    server: Server,
    gate: HomeGate<*>,
    enabled: Boolean,
    address: String,
    port: Int?,
    pin: String?,
    tlsPort: Int,
    compareWith: String,
    onChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var fetched by remember(address, port) { mutableStateOf<String?>(null) }
    var fetching by remember(address, port) { mutableStateOf(false) }
    var message by remember(address, port) { mutableStateOf("") }

    if (enabled) {
        if (pin == null) {
            Text("No certificate: plain HTTP, not encrypted.")
        } else {
            Text("Trusted certificate, SHA-256:")
            Text(groupedFingerprint(pin), fontFamily = FontFamily.Monospace)
        }
    }

    Button(
        enabled = enabled && !fetching && address.isNotEmpty() && port != null,
        onClick = {
            if (port == null) return@Button
            fetching = true
            fetched = null
            message = ""
            scope.launch {
                try {
                    val open = gate.opener()
                    if (open == null) {
                        message = "Not on the home network, nothing sent."
                    } else {
                        fetched = withContext(Dispatchers.IO) { fetchFingerprint(open, address, port) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message = "Failed: ${e.message ?: e.javaClass.simpleName}"
                }
                fetching = false
            }
        },
    ) { Text("Get certificate") }
    Text("Enter the TLS port first (default $tlsPort).", style = MaterialTheme.typography.bodySmall)

    fetched?.let { shown ->
        Text(
            when {
                pin == null -> "The server shows, SHA-256:"
                sameFingerprint(pin, shown) -> "The server shows the trusted certificate:"
                else -> "Certificate changed. The server now shows:"
            },
        )
        Text(groupedFingerprint(shown), fontFamily = FontFamily.Monospace)
        Text("Tap Trust only if it matches $compareWith.")
        Button(
            onClick = {
                if (port == null) return@Button
                scope.launch {
                    repo.trust(server, address, port, shown)
                    fetched = null
                    message = "Trusted. Address and port saved."
                    onChanged()
                }
            },
        ) { Text("Trust") }
    }

    if (message.isNotEmpty()) Text(message)

    if (pin != null) {
        Button(
            onClick = {
                scope.launch {
                    repo.removePin(server)
                    message = ""
                    onChanged()
                }
            },
        ) { Text("Remove certificate") }
    }
}

/** The wake light status line: the next alarm seen, its app, and the last send with its time. */
private fun alarmStatusText(context: Context, status: AlarmStatus, savedEnabled: Boolean): String =
    when (status.mode) {
        AlarmStatus.Mode.NOT_RUNNING -> if (savedEnabled) "Not running. Tap Save to start." else "Off"
        AlarmStatus.Mode.OFF -> "Off"
        AlarmStatus.Mode.NOT_SET_UP -> "Enter the server address and token, then tap Save."
        AlarmStatus.Mode.ON -> {
            val seen = status.seen
            val alarm = when {
                seen == null -> "not read yet"
                seen.triggerMs == null -> "none"
                else -> DateUtils.formatDateTime(
                    context,
                    seen.triggerMs,
                    DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY or
                        DateUtils.FORMAT_SHOW_TIME,
                ) + " (${seen.packageName ?: "unknown app"})"
            }
            val result = status.result?.let {
                "${it.text} ${DateFormat.getTimeFormat(context).format(Date(it.atMs))}"
            } ?: "Not sent yet"
            "Next alarm: $alarm\n$result"
        }
    }
