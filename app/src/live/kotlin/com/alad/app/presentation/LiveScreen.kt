package com.alad.app.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.alad.app.core.LiveControls
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alad.app.R
import com.alad.app.core.TokenMeter
import com.alad.app.core.Tokens
import com.alad.app.data.repository.DubbingSessionRepository
import com.alad.app.data.repository.UserPreferencesRepository
import com.alad.app.presentation.main.RecordCard
import com.alad.app.ui.theme.NeonCyan
import com.alad.app.ui.theme.TextSecondary
import kotlinx.coroutines.launch

@Composable
fun LiveScreen(repository: UserPreferencesRepository, onStart: () -> Unit, onStop: () -> Unit) {
    val scope = rememberCoroutineScope()
    val running by DubbingSessionRepository.isDubbingRunning.collectAsState()
    val status by DubbingSessionRepository.connectionStatus.collectAsState()
    val dub by DubbingSessionRepository.dubbingVolume.collectAsState()
    val dubMuted by DubbingSessionRepository.isDubbingMuted.collectAsState()
    val original by DubbingSessionRepository.originalVolumeRatio.collectAsState()
    val originalMuted by DubbingSessionRepository.isOriginalMuted.collectAsState()
    val key by repository.apiKeyFlow.collectAsState(initial = null)
    val language by repository.targetLangFlow.collectAsState(initial = "ar")
    var typed by remember { mutableStateOf("") }
    var changing by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val tokens by TokenMeter.state.collectAsState()
    LaunchedEffect(running) { TokenMeter.refresh(context) }

    Page("ALAD Direct") {
        Section {
            Text(stringResource(R.string.offline_target), color = Color.White)
            Chips(listOf("ar" to "العربية", "fr" to "Français", "en" to "English"), language.split("-")[0], true) {
                scope.launch {
                    repository.updateTargetLang(it)
                    repository.updateTargetDialect("")
                }
            }
        }

        if (key != null) {
            Section {
                if (key!!.isBlank() || changing) {
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it },
                        label = { Text(stringResource(R.string.live_key)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    KeyPageButton()
                    Text(stringResource(R.string.tokens_limit), color = TextSecondary, fontSize = 12.sp)
                    Chips(
                        listOf("500000" to "500 000", "1000000" to "1 M", "2000000" to "2 M", "5000000" to "5 M"),
                        tokens.limit.toString(), true
                    ) { TokenMeter.setLimit(context, it.toLong()) }
                    Button(
                        onClick = {
                            if (typed.trim() != key) TokenMeter.reset(context)
                            scope.launch { repository.updateApiKey(typed.trim()) }
                            changing = false
                        },
                        enabled = typed.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.live_key_save)) }
                } else {
                    TextButton(onClick = { typed = ""; changing = true }) {
                        Text(stringResource(R.string.live_key_change), color = TextSecondary)
                    }
                    TokenBar(tokens)
                    KeyPageButton()
                }
            }
        }

        Section {
            VolumeRow(
                stringResource(R.string.vol_dub), dub,
                onChange = { DubbingSessionRepository.setDubbingVolume(it) },
                onDone = { scope.launch { repository.updateVolumeRatio(DubbingSessionRepository.dubbingVolume.value) } },
                muted = dubMuted,
                mute = {
                    DubbingSessionRepository.toggleDubbingMute()
                    scope.launch { repository.updateDubbingMuted(DubbingSessionRepository.isDubbingMuted.value) }
                }
            )
            if (bluetoothConnected()) {
                val context = LocalContext.current
                remember { LiveControls.load(context) }
                val low by LiveControls.btLow.collectAsState()
                Text(stringResource(R.string.bluetooth_original), color = Color.White)
                Chips(
                    listOf("low" to stringResource(R.string.bt_low), "full" to stringResource(R.string.bt_full)),
                    if (low) "low" else "full", true
                ) { LiveControls.setBtLow(context, it == "low") }
                Text(stringResource(R.string.bt_hint), color = TextSecondary, fontSize = 11.sp)
            } else {
                VolumeRow(
                    stringResource(R.string.vol_original), original,
                    onChange = { DubbingSessionRepository.setOriginalVolumeRatio(it) },
                    onDone = {
                        scope.launch { repository.updateOriginalVolume(DubbingSessionRepository.originalVolumeRatio.value) }
                    },
                    muted = originalMuted,
                    mute = {
                        DubbingSessionRepository.toggleOriginalMute()
                        scope.launch { repository.updateOriginalMuted(DubbingSessionRepository.isOriginalMuted.value) }
                    }
                )
            }
        }

        FloatingAndSync()

        RecordCard(enabled = !running)

        Button(
            onClick = { if (running) onStop() else onStart() },
            enabled = running || !key.isNullOrBlank(),
            modifier = Modifier.fillMaxWidth().height(64.dp)
        ) {
            Text(stringResource(if (running) R.string.live_stop else R.string.live_start), fontSize = 18.sp)
        }
        Text(
            when {
                status.startsWith("Error") -> status.take(150)
                !running && key.isNullOrBlank() -> stringResource(R.string.live_key_missing)
                !running -> ""
                status.startsWith("Reconnecting") -> stringResource(R.string.status_reconnecting)
                status == "Gemini Ready" || status == "Reconnected" -> stringResource(R.string.live_running)
                else -> stringResource(R.string.live_connecting)
            },
            color = NeonCyan
        )
    }
}

/** A thin bar with the share of today's limit already used. */
@Composable
private fun TokenBar(tokens: Tokens) {
    val percent = Math.round(tokens.share * 100)
    val color = if (tokens.share < 0.8f) NeonCyan else Color(0xFFFF6B6B)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$percent %", color = color, fontSize = 12.sp)
        LinearProgressIndicator(
            progress = { tokens.share },
            color = color,
            modifier = Modifier.weight(1f).height(4.dp)
        )
    }
    Text(
        if (tokens.exhausted) stringResource(R.string.tokens_exhausted)
        else stringResource(R.string.tokens_left, tokens.used, maxOf(tokens.limit - tokens.used, 0L)),
        color = TextSecondary,
        fontSize = 11.sp
    )
}

/** Opens the Google page where the key is created. */
@Composable
private fun KeyPageButton() {
    val uri = LocalUriHandler.current
    OutlinedButton(
        onClick = { runCatching { uri.openUri("https://aistudio.google.com/app/apikey") } },
        modifier = Modifier.fillMaxWidth()
    ) { Text(stringResource(R.string.get_api_key), color = NeonCyan) }
}

/** True while Bluetooth earphones are connected. */
@Composable
private fun bluetoothConnected(): Boolean {
    val context = LocalContext.current
    val manager = remember { context.getSystemService(AudioManager::class.java) }
    fun now() = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == 26 }
    var connected by remember { mutableStateOf(now()) }
    DisposableEffect(manager) {
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { connected = now() }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { connected = now() }
        }
        manager.registerAudioDeviceCallback(callback, null)
        onDispose { manager.unregisterAudioDeviceCallback(callback) }
    }
    return connected
}

/** The floating pause / play button, and the delay of the original voice. */
@Composable
private fun FloatingAndSync() {
    val context = LocalContext.current
    remember { LiveControls.load(context) }
    val size by LiveControls.size.collectAsState()
    val sync by LiveControls.sync.collectAsState()
    var allowed by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    // The permission is given in the phone settings: look again while the screen is open
    LaunchedEffect(Unit) {
        while (true) {
            allowed = Settings.canDrawOverlays(context)
            kotlinx.coroutines.delay(1000)
        }
    }
    val shown by LiveControls.shown.collectAsState()
    Section {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.bubble_show), color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = shown, onCheckedChange = { LiveControls.setShown(context, it) })
        }
        if (!shown) {
            // Nothing to set up while the button is off
        } else if (allowed) {
            Text(stringResource(R.string.bubble_size, size), color = Color.White)
            Slider(
                value = size.toFloat(),
                onValueChange = { LiveControls.setSize(context, it.toInt()) },
                valueRange = 32f..96f
            )
        } else {
            OutlinedButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName))
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.bubble_allow), color = NeonCyan) }
        }
        Text(stringResource(R.string.sync_title), color = Color.White)
        if (bluetoothConnected()) {
            Text(stringResource(R.string.sync_bluetooth), color = TextSecondary, fontSize = 12.sp)
        } else {
            Chips(listOf("0" to "0 s", "auto" to "Auto", "2" to "2 s", "3" to "3 s"), sync, true) {
                LiveControls.setSync(context, it)
            }
            Chips(listOf("4" to "4 s", "5" to "5 s", "6" to "6 s"), sync, true) { LiveControls.setSync(context, it) }
        }
    }
}
