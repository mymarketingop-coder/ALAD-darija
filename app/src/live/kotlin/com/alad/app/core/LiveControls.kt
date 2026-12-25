package com.alad.app.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The floating button (size, pause) and the delay given to the original voice. */
object LiveControls {
    private val pausedState = MutableStateFlow(false)
    private val sizeState = MutableStateFlow(56)
    private val syncState = MutableStateFlow("auto")
    val paused = pausedState.asStateFlow()
    val size = sizeState.asStateFlow()
    /** "auto", "0" (off) or a number of seconds. */
    val sync = syncState.asStateFlow()

    private fun prefs(context: Context) = context.getSharedPreferences("alad_live", Context.MODE_PRIVATE)

    fun load(context: Context) {
        sizeState.value = prefs(context).getInt("size", 56)
        syncState.value = prefs(context).getString("sync", "auto") ?: "auto"
    }

    fun setPaused(paused: Boolean) {
        pausedState.value = paused
    }

    fun setSize(context: Context, size: Int) {
        sizeState.value = size
        prefs(context).edit().putInt("size", size).apply()
    }

    fun setSync(context: Context, sync: String) {
        syncState.value = sync
        prefs(context).edit().putString("sync", sync).apply()
    }
}
