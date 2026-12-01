package com.middle.app.ui

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.middle.app.data.Settings
import com.middle.app.viewmodel.BondedDevice
import com.middle.app.viewmodel.SettingsViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onOpenDrawer: () -> Unit,
) {
    val deviceType by viewModel.deviceType.collectAsState()
    val ringDeviceAddress by viewModel.ringDeviceAddress.collectAsState()
    val bondedDevices by viewModel.bondedDevices.collectAsState()
    val showingUnrecognisedDevices by viewModel.showingUnrecognisedDevices.collectAsState()
    val bluetoothConnectGranted by viewModel.bluetoothConnectGranted.collectAsState()
    val transcriptionProvider by viewModel.transcriptionProvider.collectAsState()
    val openAiApiKey by viewModel.openAiApiKey.collectAsState()
    val elevenLabsApiKey by viewModel.elevenLabsApiKey.collectAsState()
    val sonioxApiKey by viewModel.sonioxApiKey.collectAsState()
    val spotifyClientId by viewModel.spotifyClientId.collectAsState()
    val spotifyClientSecret by viewModel.spotifyClientSecret.collectAsState()
    val backgroundSync by viewModel.backgroundSyncEnabled.collectAsState()
    val transcription by viewModel.transcriptionEnabled.collectAsState()
    val isPaired by viewModel.isPaired.collectAsState()
    val pairingToken by viewModel.pairingToken.collectAsState()
    val pendingImport by viewModel.pendingImport.collectAsState()
    var showUnpairDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current

    // CreateDocument and OpenDocument put the file where the user chooses, so
    // the app needs no storage permission on any Android version.
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportSettings(uri)
        }
    }
    // The mime filter is deliberately broad: providers report the type of a
    // .json file inconsistently, so a narrow filter would grey out valid files.
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.prepareImport(uri)
        }
    }

    // The bonded list is read when the picker is shown rather than when the view
    // model is created, because the activity asks for BLUETOOTH_CONNECT after
    // the view models exist and the current permission state is only known once
    // the picker renders.
    LaunchedEffect(deviceType) {
        if (Settings.usesRing(deviceType)) {
            viewModel.refreshBondedDevices()
        }
    }

    // Each provider keeps its own key, so switching provider does not overwrite
    // the key of the one that was selected before.
    val providerApiKey = when (transcriptionProvider) {
        Settings.TRANSCRIPTION_PROVIDER_ELEVENLABS -> elevenLabsApiKey
        Settings.TRANSCRIPTION_PROVIDER_SONIOX -> sonioxApiKey
        else -> openAiApiKey
    }
    val providerApiKeyLabel = when (transcriptionProvider) {
        Settings.TRANSCRIPTION_PROVIDER_ELEVENLABS -> "ElevenLabs API key"
        Settings.TRANSCRIPTION_PROVIDER_SONIOX -> "Soniox API key"
        else -> "OpenAI API key"
    }
    val providerApiKeyPlaceholder = when (transcriptionProvider) {
        Settings.TRANSCRIPTION_PROVIDER_ELEVENLABS -> "xi-..."
        Settings.TRANSCRIPTION_PROVIDER_SONIOX -> "snx_..."
        else -> "sk-..."
    }
    val providerApiKeyHelp = when (transcriptionProvider) {
        Settings.TRANSCRIPTION_PROVIDER_ELEVENLABS ->
            "Create an API key in your ElevenLabs profile settings."
        Settings.TRANSCRIPTION_PROVIDER_SONIOX ->
            "Create an API key in the Soniox console."
        else -> "Create an API key in your OpenAI account settings."
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(Icons.Default.Menu, contentDescription = "Open menu")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            Text("Sync device", style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = deviceType == Settings.DEVICE_TYPE_PENDANT,
                    onClick = { viewModel.setDeviceType(Settings.DEVICE_TYPE_PENDANT) },
                )
                Text("Pendant")
                Spacer(modifier = Modifier.weight(1f))
                RadioButton(
                    selected = deviceType == Settings.DEVICE_TYPE_RING,
                    onClick = { viewModel.setDeviceType(Settings.DEVICE_TYPE_RING) },
                )
                Text("Ring")
                Spacer(modifier = Modifier.weight(1f))
                RadioButton(
                    selected = deviceType == Settings.DEVICE_TYPE_BOTH,
                    onClick = { viewModel.setDeviceType(Settings.DEVICE_TYPE_BOTH) },
                )
                Text("Both")
            }

            if (Settings.usesRing(deviceType)) {
                Spacer(modifier = Modifier.height(16.dp))
                Text("Paired ring", style = MaterialTheme.typography.titleSmall)
                Spacer(modifier = Modifier.height(4.dp))
                when {
                    !bluetoothConnectGranted -> Text(
                        text = "Bluetooth permission is required to list paired rings.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    bondedDevices.isEmpty() -> Text(
                        text = "No paired devices found. Pair the ring in Android's Bluetooth settings first.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    else -> Column {
                        if (showingUnrecognisedDevices) {
                            Text(
                                text = "No ring recognised among the paired devices, so all of them are listed. Pick the ring yourself.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                        }
                        bondedDevices.forEach { device ->
                            RingDeviceOption(
                                device = device,
                                selected = device.address == ringDeviceAddress,
                                onSelect = { viewModel.setRingDeviceAddress(device.address) },
                            )
                        }
                    }
                }
                if (ringDeviceAddress.isEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "No ring selected.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Text("Transcription provider", style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(4.dp))
            Column {
                ProviderOption(
                    label = "OpenAI",
                    selected = transcriptionProvider == Settings.TRANSCRIPTION_PROVIDER_OPENAI,
                    onSelect = {
                        viewModel.setTranscriptionProvider(Settings.TRANSCRIPTION_PROVIDER_OPENAI)
                    },
                )
                ProviderOption(
                    label = "ElevenLabs",
                    selected = transcriptionProvider == Settings.TRANSCRIPTION_PROVIDER_ELEVENLABS,
                    onSelect = {
                        viewModel.setTranscriptionProvider(Settings.TRANSCRIPTION_PROVIDER_ELEVENLABS)
                    },
                )
                ProviderOption(
                    label = "Soniox",
                    selected = transcriptionProvider == Settings.TRANSCRIPTION_PROVIDER_SONIOX,
                    onSelect = {
                        viewModel.setTranscriptionProvider(Settings.TRANSCRIPTION_PROVIDER_SONIOX)
                    },
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(providerApiKeyLabel, style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(4.dp))
            OutlinedTextField(
                value = providerApiKey,
                onValueChange = {
                    when (transcriptionProvider) {
                        Settings.TRANSCRIPTION_PROVIDER_ELEVENLABS ->
                            viewModel.setElevenLabsApiKey(it)
                        Settings.TRANSCRIPTION_PROVIDER_SONIOX ->
                            viewModel.setSonioxApiKey(it)
                        else -> viewModel.setOpenAiApiKey(it)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                placeholder = { Text(providerApiKeyPlaceholder) },
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = providerApiKeyHelp,
                style = MaterialTheme.typography.bodySmall,
            )
            if (transcription && providerApiKey.isBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Automatic transcription is enabled, but this provider has no API key.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            Text("Spotify", style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(4.dp))
            OutlinedTextField(
                value = spotifyClientId,
                onValueChange = { viewModel.setSpotifyClientId(it) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Client ID") },
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = spotifyClientSecret,
                onValueChange = { viewModel.setSpotifyClientSecret(it) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                label = { Text("Client Secret") },
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Create an app at developer.spotify.com and paste its Client ID and Client Secret.",
                style = MaterialTheme.typography.bodySmall,
            )

            Spacer(modifier = Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Background sync", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Automatically sync when pendant is nearby",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(
                    checked = backgroundSync,
                    onCheckedChange = { viewModel.setBackgroundSync(it) },
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Automatic transcription", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Transcribe recordings after sync",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(
                    checked = transcription,
                    onCheckedChange = { viewModel.setTranscription(it) },
                )
            }

            if (isPaired) {
                Spacer(modifier = Modifier.height(24.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))
                Text("Pairing token", style = MaterialTheme.typography.titleSmall)
                Spacer(modifier = Modifier.height(4.dp))
                SelectionContainer {
                    Text(
                        text = pairingToken,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedButton(
                    onClick = { showUnpairDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Unpair pendant",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))
            Text("Backup", style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(4.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { exportLauncher.launch("middle-settings.json") },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Export settings")
                }
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedButton(
                    onClick = { importLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Import settings")
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "The exported file holds your API keys and pairing token as plain text. Keep it private.",
                style = MaterialTheme.typography.bodySmall,
            )

            Spacer(modifier = Modifier.height(24.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))
            Text("Assistant", style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Long-press power then starts a recording, which stops when you stop talking.",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = { context.openVoiceInputSettings() },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Set as digital assistant")
            }

            if (showUnpairDialog) {
                AlertDialog(
                    onDismissRequest = { showUnpairDialog = false },
                    title = { Text("Unpair pendant?") },
                    text = { Text("You will need to re-pair with a pendant to sync recordings.") },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                viewModel.unpairPendant()
                                showUnpairDialog = false
                            },
                        ) {
                            Text("Unpair", color = MaterialTheme.colorScheme.error)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showUnpairDialog = false }) {
                            Text("Cancel")
                        }
                    },
                )
            }

            if (pendingImport != null) {
                AlertDialog(
                    onDismissRequest = { viewModel.cancelImport() },
                    title = { Text("Import settings?") },
                    text = { Text("Settings in the file replace the ones in the app. Settings the file does not have stay as they are.") },
                    confirmButton = {
                        TextButton(onClick = { viewModel.applyImport() }) {
                            Text("Import")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.cancelImport() }) {
                            Text("Cancel")
                        }
                    },
                )
            }
        }
    }
}

/**
 * Opens the system's assistant picker. ROLE_ASSISTANT cannot be requested, so
 * the only in-app action is to deep-link to the settings screen; a device with
 * no such screen falls back to the general settings.
 */
private fun Context.openVoiceInputSettings() {
    val picker = Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS)
    val target = if (picker.resolveActivity(packageManager) != null) {
        picker
    } else {
        Intent(android.provider.Settings.ACTION_SETTINGS)
    }
    startActivity(target)
}

@Composable
private fun ProviderOption(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = onSelect,
        )
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun RingDeviceOption(
    device: BondedDevice,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = onSelect,
        )
        Column {
            Text(
                text = device.name ?: "Unnamed device",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = device.address,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}
