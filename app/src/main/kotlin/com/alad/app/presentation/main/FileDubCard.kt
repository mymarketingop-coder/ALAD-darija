package com.alad.app.presentation.main

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alad.app.R
import com.alad.app.core.LocaleHelper
import com.alad.app.core.dub.FileDubOptions
import com.alad.app.core.dub.FileDubber
import com.alad.app.core.offline.OfflinePacks
import com.alad.app.core.service.DubWorkService
import com.alad.app.ui.theme.*

@Composable
fun LanguageRow() {
    val context = LocalContext.current
    val current = LocaleHelper.get(context)
    val options = listOf("" to "Auto", "fr" to "Français", "ar" to "العربية", "en" to "English")
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        options.forEach { (code, label) ->
            FilterChip(
                selected = current == code,
                onClick = {
                    LocaleHelper.set(context, code)
                    (context as? Activity)?.recreate()
                },
                label = { Text(label, fontSize = 12.sp) },
                colors = FilterChipDefaults.filterChipColors(labelColor = Color.White)
            )
        }
    }
}

@Composable
private fun ChoiceRow(
    options: List<Pair<String, Int>>,
    selected: String,
    enabled: Boolean,
    onSelect: (String) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { (code, label) ->
            FilterChip(
                selected = selected == code,
                enabled = enabled,
                onClick = { onSelect(code) },
                label = { Text(stringResource(label), fontSize = 12.sp) },
                colors = FilterChipDefaults.filterChipColors(labelColor = Color.White)
            )
        }
    }
}

@Composable
fun FileDubCard(enabled: Boolean) {
    val context = LocalContext.current
    val view = LocalView.current
    val state by FileDubber.state.collectAsState()
    var keepOriginal by remember { mutableStateOf(false) }
    // File dubbing keeps its own style and voice, apart from live dubbing
    val saved = remember { context.getSharedPreferences("alad_ui", android.content.Context.MODE_PRIVATE) }
    var style by remember { mutableStateOf(saved.getString("file_style", "eg") ?: "eg") }
    var voice by remember { mutableStateOf(saved.getString("file_voice", "Kore") ?: "Kore") }

    var language by remember { mutableStateOf(saved.getString("file_language", "ar") ?: "ar") }
    var offline by remember { mutableStateOf(saved.getBoolean("file_offline", false)) }
    var source by remember { mutableStateOf(saved.getString("offline_source", "") ?: "") }
    var target by remember { mutableStateOf(saved.getString("offline_target", "ar") ?: "ar") }
    var offlineVoice by remember { mutableStateOf(saved.getInt("offline_voice", 0)) }
    val packs by OfflinePacks.state.collectAsState()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            FileDubber.start(
                context, uri,
                FileDubOptions(style, voice, keepOriginal, offline, source, target, offlineVoice, language)
            )
            DubWorkService.start(context)
        }
    }

    // The screen stays on while a file is being dubbed
    DisposableEffect(state.running) {
        view.keepScreenOn = state.running
        onDispose { view.keepScreenOn = false }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0x22FFFFFF))
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.file_title), color = Color.White, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.file_hint), color = TextSecondary, fontSize = 12.sp)
            Chips(
                listOf("on" to stringResource(R.string.mode_online), "off" to stringResource(R.string.mode_offline)),
                if (offline) "off" else "on",
                !state.running
            ) {
                offline = it == "off"
                saved.edit().putBoolean("file_offline", offline).apply()
            }
            if (offline) {
                OfflineOptions(
                    enabled = !state.running,
                    source = source,
                    onSource = { source = it; saved.edit().putString("offline_source", it).apply() },
                    target = target,
                    onTarget = { target = it; saved.edit().putString("offline_target", it).apply() },
                    voice = offlineVoice,
                    onVoice = { offlineVoice = it; saved.edit().putInt("offline_voice", it).apply() }
                )
            } else {
                Text(stringResource(R.string.offline_target), color = Color.White, fontSize = 13.sp)
                Chips(
                    listOf("ar" to "العربية", "fr" to "Français", "en" to "English"),
                    language, !state.running
                ) {
                    language = it
                    saved.edit().putString("file_language", it).apply()
                }
                Text(stringResource(R.string.file_style), color = Color.White, fontSize = 13.sp)
                ChoiceRow(
                    listOf("eg" to R.string.style_eg, "dz" to R.string.style_dz, "fusha" to R.string.style_fusha),
                    style,
                    !state.running
                ) {
                    style = it
                    saved.edit().putString("file_style", it).apply()
                }
                Text(stringResource(R.string.file_voice), color = Color.White, fontSize = 13.sp)
                ChoiceRow(
                    listOf(
                        "Kore" to R.string.file_voice_kore,
                        "Aoede" to R.string.file_voice_aoede,
                        "Puck" to R.string.file_voice_puck,
                        "Charon" to R.string.file_voice_charon,
                        "Fenrir" to R.string.file_voice_fenrir
                    ),
                    voice,
                    !state.running
                ) {
                    voice = it
                    saved.edit().putString("file_voice", it).apply()
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = keepOriginal,
                    onCheckedChange = { keepOriginal = it },
                    enabled = !state.running
                )
                Text(stringResource(R.string.file_keep_original), color = TextSecondary, fontSize = 13.sp)
            }
            if (state.running) {
                LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
            }
            if (state.message.isNotEmpty()) {
                Text(state.message, color = NeonCyan, fontSize = 13.sp)
            }
            Button(
                onClick = {
                    if (state.running) FileDubber.cancel() else picker.launch(arrayOf("video/*"))
                },
                enabled = state.running || (enabled && (!offline || packs.ready)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(if (state.running) R.string.file_cancel else R.string.file_choose))
            }
            state.result?.let { uri ->
                OutlinedButton(
                    onClick = {
                        try {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW)
                                    .setDataAndType(uri, "video/mp4")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            )
                        } catch (e: Exception) {
                            Toast.makeText(context, e.message ?: "", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.file_open))
                }
            }
        }
    }
}
