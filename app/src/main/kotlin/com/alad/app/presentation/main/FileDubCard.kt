package com.alad.app.presentation.main

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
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
import com.alad.app.core.dub.FileDubber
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
fun FileDubCard(enabled: Boolean) {
    val context = LocalContext.current
    val view = LocalView.current
    val state by FileDubber.state.collectAsState()
    var keepOriginal by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) FileDubber.start(context, uri, keepOriginal)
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
                enabled = state.running || enabled,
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
