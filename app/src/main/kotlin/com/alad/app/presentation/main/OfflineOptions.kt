package com.alad.app.presentation.main

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alad.app.R
import com.alad.app.core.offline.OfflineEngine
import com.alad.app.core.offline.OfflinePacks
import com.alad.app.core.service.DubWorkService
import com.alad.app.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun Chips(options: List<Pair<String, String>>, selected: String, enabled: Boolean, onSelect: (String) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { (code, label) ->
            FilterChip(
                selected = selected == code,
                enabled = enabled,
                onClick = { onSelect(code) },
                label = { Text(label, fontSize = 12.sp) },
                colors = FilterChipDefaults.filterChipColors(labelColor = Color.White)
            )
        }
    }
}

/** Settings of the dubbing that works without Internet. */
@Composable
fun OfflineOptions(
    enabled: Boolean,
    source: String,
    onSource: (String) -> Unit,
    target: String,
    onTarget: (String) -> Unit,
    voice: Int,
    onVoice: (Int) -> Unit
) {
    val context = LocalContext.current
    val packs by OfflinePacks.state.collectAsState()
    val scope = rememberCoroutineScope()
    var playing by remember { mutableStateOf(false) }
    var kept by remember { mutableStateOf(OfflinePacks.canKeep(context)) }
    var confirm by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        kept = OfflinePacks.canKeep(context)
        OfflinePacks.refresh(context)
    }

    // Looks again when coming back from the Android settings
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                kept = OfflinePacks.canKeep(context)
                OfflinePacks.refresh(context)
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            text = { Text(stringResource(R.string.packs_delete_question)) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    OfflinePacks.delete(context)
                }) { Text(stringResource(R.string.packs_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.file_cancel)) }
            }
        )
    }

    Text(stringResource(R.string.offline_hint), color = TextSecondary, fontSize = 12.sp)
    if (packs.running) {
        LinearProgressIndicator(progress = { packs.progress }, modifier = Modifier.fillMaxWidth())
    }
    if (packs.message.isNotEmpty()) {
        Text(packs.message, color = NeonCyan, fontSize = 13.sp)
    }
    if (!packs.ready || packs.running) {
        Button(
            onClick = {
                if (packs.running) {
                    OfflinePacks.cancel()
                } else {
                    OfflinePacks.download(context)
                    DubWorkService.start(context)
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(if (packs.running) R.string.file_cancel else R.string.offline_download))
        }
    }

    Text(
        stringResource(if (kept) R.string.packs_keep_on else R.string.packs_keep_off),
        color = TextSecondary,
        fontSize = 12.sp
    )
    if (!kept) {
        OutlinedButton(
            onClick = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:" + context.packageName)
                            )
                        )
                    } catch (e: Exception) {
                        Toast.makeText(context, e.message ?: "", Toast.LENGTH_LONG).show()
                    }
                } else {
                    ask.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            },
            enabled = enabled && !packs.running,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.packs_keep_button))
        }
    }
    if (OfflinePacks.hasFiles(context)) {
        OutlinedButton(
            onClick = { confirm = true },
            enabled = enabled && !packs.running,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.packs_delete))
        }
    }

    Text(stringResource(R.string.offline_source), color = Color.White, fontSize = 13.sp)
    Chips(
        listOf(
            "" to stringResource(R.string.offline_auto),
            "en" to "English",
            "fr" to "Français",
            "ar" to "العربية",
            "es" to "Español"
        ),
        source, enabled, onSource
    )
    Text(stringResource(R.string.offline_target), color = Color.White, fontSize = 13.sp)
    Chips(listOf("ar" to "العربية", "fr" to "Français", "en" to "English"), target, enabled, onTarget)
    Text(stringResource(R.string.file_voice), color = Color.White, fontSize = 13.sp)
    val woman = stringResource(R.string.offline_woman)
    val man = stringResource(R.string.offline_man)
    Chips(
        (0..9).map { it.toString() to if (it < 5) "$woman ${it + 1}" else "$man ${it - 4}" },
        voice.toString(), enabled
    ) { onVoice(it.toInt()) }
    OutlinedButton(
        onClick = {
            playing = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { OfflineEngine.preview(context, target, voice) }
                } catch (e: Exception) {
                    Toast.makeText(context, e.message ?: "", Toast.LENGTH_LONG).show()
                } finally {
                    playing = false
                }
            }
        },
        enabled = enabled && packs.ready && !playing,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(stringResource(R.string.offline_listen))
    }
}
