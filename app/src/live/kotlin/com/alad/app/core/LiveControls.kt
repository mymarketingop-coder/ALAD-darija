package com.alad.app.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The floating button (size, pause) and the delay given to the original voice. */
object LiveControls {
    private val pausedState = MutableStateFlow(false)
    private val sizeState = MutableStateFlow(56)
    private val syncState = MutableStateFlow("0")
    private val btLowState = MutableStateFlow(true)
    /** With Bluetooth: true keeps the original low, false leaves it at its normal level. */
    val btLow = btLowState.asStateFlow()
    private val shownState = MutableStateFlow(true)
    val paused = pausedState.asStateFlow()
    /** Whether the user wants the floating button at all. */
    val shown = shownState.asStateFlow()
    val size = sizeState.asStateFlow()
    /** "auto", "0" (off) or a number of seconds. */
    val sync = syncState.asStateFlow()

    private fun prefs(context: Context) = context.getSharedPreferences("alad_live", Context.MODE_PRIVATE)

    fun load(context: Context) {
        sizeState.value = prefs(context).getInt("size", 56)
        syncState.value = prefs(context).getString("sync", "0") ?: "0"
        btLowState.value = prefs(context).getBoolean("bt_low", true)
        shownState.value = prefs(context).getBoolean("shown", true)
    }

    fun setPaused(paused: Boolean) {
        pausedState.value = paused
    }

    fun setShown(context: Context, shown: Boolean) {
        shownState.value = shown
        prefs(context).edit().putBoolean("shown", shown).apply()
    }

    fun setBtLow(context: Context, low: Boolean) {
        btLowState.value = low
        prefs(context).edit().putBoolean("bt_low", low).apply()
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
