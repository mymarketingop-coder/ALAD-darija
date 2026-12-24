package com.alad.app.presentation.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alad.app.R
import com.alad.app.core.record.LiveRecorder
import com.alad.app.ui.theme.TextSecondary

/** Choice to record the screen and the dubbed voice during live dubbing. */
@Composable
fun RecordCard(enabled: Boolean) {
    val context = LocalContext.current
    val state by LiveRecorder.state.collectAsState()
    var on by remember { mutableStateOf(LiveRecorder.isEnabled(context)) }
    var landscape by remember { mutableStateOf(LiveRecorder.isLandscape(context)) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0x22FFFFFF))
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.record_title),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = on,
                    enabled = enabled,
                    onCheckedChange = {
                        on = it
                        LiveRecorder.setEnabled(context, it)
                    }
                )
            }
            Text(stringResource(R.string.record_hint), color = TextSecondary, fontSize = 12.sp)
            if (on) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(true to R.string.record_landscape, false to R.string.record_portrait).forEach { (value, label) ->
                        FilterChip(
                            selected = landscape == value,
                            enabled = enabled,
                            onClick = {
                                landscape = value
                                LiveRecorder.setLandscape(context, value)
                            },
                            label = { Text(stringResource(label)) },
                            colors = FilterChipDefaults.filterChipColors(labelColor = Color.White)
                        )
                    }
                }
            }
            if (state.message.isNotEmpty()) {
                Text(state.message, color = Color.White, fontSize = 13.sp)
            }
        }
    }
}
