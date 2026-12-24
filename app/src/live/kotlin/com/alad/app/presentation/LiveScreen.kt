package com.alad.app.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alad.app.R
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
                    Button(
                        onClick = {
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
