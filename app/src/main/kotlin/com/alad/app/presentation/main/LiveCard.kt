package com.alad.app.presentation.main

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import com.alad.app.R
import com.alad.app.core.service.VolumeKeyService
import com.alad.app.ui.theme.*

/** Choice of the voice source for live dubbing, and of what the volume buttons do. */
@Composable
fun LiveCard(enabled: Boolean) {
    val context = LocalContext.current
    val saved = remember { context.getSharedPreferences("alad_ui", Context.MODE_PRIVATE) }
    var packs by remember { mutableStateOf(saved.getBoolean("live_offline", false)) }
    var source by remember { mutableStateOf(saved.getString("live_source", "") ?: "") }
    var target by remember { mutableStateOf(saved.getString("live_target", "ar") ?: "ar") }
    var voice by remember { mutableStateOf(saved.getInt("live_voice", 0)) }
    var keys by remember { mutableStateOf(VolumeKeyService.isEnabled(context)) }

    // Looks again when coming back from the Android settings
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) keys = VolumeKeyService.isEnabled(context)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0x22FFFFFF))
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.live_title), color = Color.White, fontWeight = FontWeight.Bold)
            Chips(
                listOf("gemini" to stringResource(R.string.live_gemini), "packs" to stringResource(R.string.live_packs)),
                if (packs) "packs" else "gemini",
                enabled
            ) {
                packs = it == "packs"
                saved.edit().putBoolean("live_offline", packs).apply()
            }
            if (packs) {
                Text(stringResource(R.string.live_delay), color = NeonCoral, fontSize = 12.sp)
                OfflineOptions(
                    enabled = enabled,
                    source = source,
                    onSource = { source = it; saved.edit().putString("live_source", it).apply() },
                    target = target,
                    onTarget = { target = it; saved.edit().putString("live_target", it).apply() },
                    voice = voice,
                    onVoice = { voice = it; saved.edit().putInt("live_voice", it).apply() }
                )
            }
            Text(
                stringResource(if (keys) R.string.keys_on else R.string.keys_off),
                color = TextSecondary,
                fontSize = 12.sp
            )
            OutlinedButton(
                onClick = {
                    try {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    } catch (e: Exception) {
                        Toast.makeText(context, e.message ?: "", Toast.LENGTH_LONG).show()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.keys_button))
            }
        }
    }
}
