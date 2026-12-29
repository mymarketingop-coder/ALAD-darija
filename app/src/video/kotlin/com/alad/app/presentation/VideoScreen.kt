package com.alad.app.presentation

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.alad.app.R
import com.alad.app.core.dub.FileDubOptions
import com.alad.app.core.dub.FileDubber
import com.alad.app.core.offline.OfflineEngine
import com.alad.app.core.offline.OfflinePacks
import com.alad.app.core.service.DubWorkService
import com.alad.app.ui.theme.NeonCyan
import com.alad.app.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val googleVoices = listOf(
    "Kore" to R.string.file_voice_kore, "Aoede" to R.string.file_voice_aoede, "Puck" to R.string.file_voice_puck,
    "Charon" to R.string.file_voice_charon, "Fenrir" to R.string.file_voice_fenrir
)

@Composable
fun VideoScreen() {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val saved = remember { context.getSharedPreferences("alad_ui", Context.MODE_PRIVATE) }
    val state by FileDubber.state.collectAsState()
    val packs by OfflinePacks.state.collectAsState()
    var source by remember { mutableStateOf(saved.getString("offline_source", "en") ?: "en") }
    var target by remember { mutableStateOf(saved.getString("offline_target", "ar") ?: "ar") }
    var voice by remember { mutableStateOf(saved.getInt("offline_voice", 0)) }
    var dub by remember { mutableStateOf(saved.getFloat("dub_volume", 1f)) }
    var original by remember { mutableStateOf(saved.getFloat("original_volume", 0.2f)) }
    var kept by remember { mutableStateOf(OfflinePacks.canKeep(context)) }
    var confirm by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    val google = remember { context.getSharedPreferences("alad_online", Context.MODE_PRIVATE) }
    var online by remember { mutableStateOf(google.getBoolean("online", false)) }
    var apiKey by remember { mutableStateOf(google.getString("key", "").orEmpty()) }
    var style by remember { mutableStateOf(google.getString("style", "eg") ?: "eg") }
    var onlineVoice by remember { mutableStateOf(google.getString("voice", "Kore") ?: "Kore") }
    var language by remember { mutableStateOf(google.getString("language", "ar") ?: "ar") }

    // Without this, newer phones show neither the progress nor the "finished" notice
    val notices = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notices.launch("android.permission.POST_NOTIFICATIONS")
    }
    val power = remember { context.getSystemService(PowerManager::class.java) }
    var unrestricted by remember { mutableStateOf(power.isIgnoringBatteryOptimizations(context.packageName)) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            FileDubber.start(context, uri, FileDubOptions(
                source, if (online) language else target, voice, dub, original,
                online, apiKey.trim(), style, onlineVoice
            ))
            DubWorkService.start(context)
        }
    }
    val storage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        kept = OfflinePacks.canKeep(context)
        OfflinePacks.refresh(context)
    }

    // Looks again when coming back from the Android settings
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                kept = OfflinePacks.canKeep(context)
                unrestricted = power.isIgnoringBatteryOptimizations(context.packageName)
                OfflinePacks.refresh(context)
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(state.running) {
        view.keepScreenOn = state.running
        onDispose { view.keepScreenOn = false }
    }

    fun keep() {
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
            storage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            text = { Text(stringResource(R.string.packs_delete_question)) },
            confirmButton = {
                TextButton(onClick = { confirm = false; OfflinePacks.delete(context) }) {
                    Text(stringResource(R.string.packs_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.file_cancel)) }
            }
        )
    }

    val busy = state.running || packs.running

    Page("ALAD Vidéo") {
        Section {
            Chips(
                listOf("pack" to stringResource(R.string.mode_offline), "google" to stringResource(R.string.mode_online)),
                if (online) "google" else "pack", !busy
            ) { online = it == "google"; google.edit().putBoolean("online", online).apply() }
        }

        if (!online) Section {
            if (packs.running) LinearProgressIndicator(progress = { packs.progress }, modifier = Modifier.fillMaxWidth())
            if (packs.message.isNotEmpty()) Text(packs.message, color = NeonCyan, fontSize = 13.sp)
            else if (packs.ready) Text(stringResource(R.string.offline_ready), color = NeonCyan, fontSize = 13.sp)
            Text(
                stringResource(if (kept) R.string.packs_keep_on else R.string.packs_keep_off),
                color = TextSecondary, fontSize = 12.sp
            )
            if (!kept) {
                OutlinedButton(onClick = { keep() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.packs_keep_button))
                }
            }
            if (!packs.ready || packs.running) {
                Button(
                    onClick = {
                        if (packs.running) OfflinePacks.cancel() else {
                            OfflinePacks.download(context)
                            DubWorkService.start(context)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(if (packs.running) R.string.file_cancel else R.string.offline_download))
                }
            }
            if (packs.ready && !busy) {
                TextButton(onClick = { confirm = true }) {
                    Text(stringResource(R.string.packs_delete), color = TextSecondary)
                }
            }
        }

        if (online) Section {
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it; google.edit().putString("key", it).apply() },
                label = { Text(stringResource(R.string.gemini_key)) },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth()
            )
            TextButton(onClick = {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/app/apikey"))
                    )
                }
            }) { Text(stringResource(R.string.gemini_key_get), color = NeonCyan) }
            Text(stringResource(R.string.offline_target), color = Color.White)
            Chips(listOf("ar" to "العربية", "fr" to "Français", "en" to "English"), language, !busy) {
                language = it; google.edit().putString("language", it).apply()
            }
            if (language == "ar") {
                Chips(
                    listOf(
                        "eg" to stringResource(R.string.style_eg), "dz" to stringResource(R.string.style_dz),
                        "fusha" to stringResource(R.string.style_fusha),
                        "kw" to stringResource(R.string.style_kw), "jo" to stringResource(R.string.style_jo),
                        "sa" to stringResource(R.string.style_sa)
                    ),
                    style, !busy
                ) { style = it; google.edit().putString("style", it).apply() }
            }
            Text(stringResource(R.string.file_voice), color = Color.White)
            Chips(googleVoices.map { it.first to stringResource(it.second) }, onlineVoice, !busy) {
                onlineVoice = it; google.edit().putString("voice", it).apply()
            }
            Text(stringResource(R.string.online_hint), color = TextSecondary, fontSize = 12.sp)
        } else Section {
            Text(stringResource(R.string.offline_source), color = Color.White)
            Chips(
                listOf("en" to "English", "fr" to "Français", "ar" to "العربية", "es" to "Español"),
                source, !busy
            ) { source = it; saved.edit().putString("offline_source", it).apply() }
            val detect = { source = ""; saved.edit().putString("offline_source", "").apply() }
            if (source.isEmpty()) {
                Button(onClick = detect, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("✓ " + stringResource(R.string.offline_auto))
                }
            } else {
                OutlinedButton(onClick = detect, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.offline_auto))
                }
            }
            Text(stringResource(R.string.offline_target), color = Color.White)
            Chips(
                listOf(
                    "ar" to "العربية", OfflineEngine.EGYPTIAN to stringResource(R.string.egypt_choice),
                    "fr" to "Français", "en" to "English"
                ),
                target, !busy
            ) {
                target = it
                saved.edit().putString("offline_target", it).apply()
            }
            if (target == OfflineEngine.EGYPTIAN) {
                Text(stringResource(R.string.egypt_hint), color = TextSecondary, fontSize = 12.sp)
                if (!OfflinePacks.egyptianReady(context)) {
                    Button(
                        onClick = {
                            if (packs.running) OfflinePacks.cancel() else {
                                OfflinePacks.downloadEgyptian(context)
                                DubWorkService.start(context)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(if (packs.running) R.string.file_cancel else R.string.egypt_download)) }
                }
            }
            Text(stringResource(R.string.file_voice), color = Color.White)
            val woman = stringResource(R.string.offline_woman)
            val man = stringResource(R.string.offline_man)
            Chips(
                (0..9).map { it.toString() to if (it < 5) "$woman ${it + 1}" else "$man ${it - 4}" },
                voice.coerceIn(0, 9).toString(), !busy
            ) { voice = it.toInt(); saved.edit().putInt("offline_voice", voice).apply() }
            TextButton(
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
                enabled = packs.ready && !busy && !playing
            ) { Text("▶ " + stringResource(R.string.offline_listen)) }
        }

        Section {
            VolumeRow(
                stringResource(R.string.vol_dub), dub,
                onChange = { dub = it }, onDone = { saved.edit().putFloat("dub_volume", dub).apply() }
            )
            VolumeRow(
                stringResource(R.string.vol_original), original,
                onChange = { original = it },
                onDone = { saved.edit().putFloat("original_volume", original).apply() }
            )
            if (state.canRemix && !state.running) {
                OutlinedButton(
                    onClick = {
                        FileDubber.remix(context, dub, original)
                        DubWorkService.start(context)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.video_apply_volume)) }
            }
        }

        Button(
            onClick = { if (state.running) FileDubber.cancel() else picker.launch(arrayOf("video/*")) },
            enabled = state.running || if (online) apiKey.isNotBlank() && !packs.running
            else packs.ready && !packs.running &&
                (target != OfflineEngine.EGYPTIAN || OfflinePacks.egyptianReady(context)),
            modifier = Modifier.fillMaxWidth().height(64.dp)
        ) {
            Text(stringResource(if (state.running) R.string.file_cancel else R.string.file_choose), fontSize = 18.sp)
        }
        if (state.running) LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
        if (state.message.isNotEmpty()) Text(state.message, color = NeonCyan)
        Text(stringResource(R.string.background_hint), color = TextSecondary, fontSize = 12.sp)
        if (!unrestricted) {
            TextButton(onClick = {
                runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }) { Text(stringResource(R.string.background_battery), color = NeonCyan) }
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
            ) { Text(stringResource(R.string.file_open)) }
        }
    }
}
