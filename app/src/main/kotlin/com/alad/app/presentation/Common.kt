package com.alad.app.presentation

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alad.app.core.LocaleHelper

/** A dark, scrolling page with the title and the choice of the interface language. */
@Composable
fun Page(title: String, content: @Composable ColumnScope.() -> Unit) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0F19))
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Chips(
            listOf("" to "Auto", "fr" to "Français", "ar" to "العربية", "en" to "English"),
            LocaleHelper.get(context), true
        ) {
            LocaleHelper.set(context, it)
            (context as? Activity)?.recreate()
        }
        content()
    }
}

@Composable
fun Section(content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0x22FFFFFF))) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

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
                label = { Text(label, fontSize = 13.sp) },
                colors = FilterChipDefaults.filterChipColors(labelColor = Color.White)
            )
        }
    }
}

/** One volume, with its percentage. [mute] adds a button on the side. */
@Composable
fun VolumeRow(
    label: String,
    value: Float,
    onChange: (Float) -> Unit,
    onDone: () -> Unit = {},
    muted: Boolean = false,
    mute: (() -> Unit)? = null
) {
    Text("$label : ${if (muted) 0 else Math.round(value * 100)} %", color = Color.White, fontSize = 14.sp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (mute != null) {
            TextButton(onClick = mute) { Text(if (muted) "🔇" else "🔊", fontSize = 22.sp) }
        }
        Slider(value = value, onValueChange = onChange, onValueChangeFinished = onDone, modifier = Modifier.weight(1f))
    }
}
