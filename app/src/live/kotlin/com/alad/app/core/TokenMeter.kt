package com.alad.app.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Counts the tokens of the day. Google does not tell an app how many are left, so the
 * bar compares this count with a daily limit chosen by the user.
 */
data class Tokens(val used: Long = 0, val limit: Long = 1_000_000, val exhausted: Boolean = false) {
    val share: Float get() = if (exhausted) 1f else (used.toFloat() / limit).coerceIn(0f, 1f)
}

object TokenMeter {
    private val _state = MutableStateFlow(Tokens())
    val state: StateFlow<Tokens> = _state

    private fun prefs(context: Context) = context.getSharedPreferences("alad_tokens", Context.MODE_PRIVATE)

    /** Google starts a new day at midnight, Pacific time. */
    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("America/Los_Angeles") }
        .format(Date())

    @Synchronized
    fun refresh(context: Context) {
        val p = prefs(context)
        val same = p.getString("day", "") == today()
        _state.value = Tokens(
            if (same) p.getLong("used", 0) else 0,
            p.getLong("limit", 1_000_000),
            same && p.getBoolean("exhausted", false)
        )
    }

    private fun save(context: Context, tokens: Tokens) {
        prefs(context).edit()
            .putString("day", today())
            .putLong("used", tokens.used)
            .putLong("limit", tokens.limit)
            .putBoolean("exhausted", tokens.exhausted)
            .apply()
        _state.value = tokens
    }

    @Synchronized
    fun add(context: Context, count: Long) {
        refresh(context)
        save(context, _state.value.copy(used = _state.value.used + count, exhausted = false))
    }

    @Synchronized
    fun exhausted(context: Context) {
        refresh(context)
        save(context, _state.value.copy(exhausted = true))
    }

    @Synchronized
    fun setLimit(context: Context, limit: Long) {
        refresh(context)
        save(context, _state.value.copy(limit = limit))
    }

    /** A new key starts from zero. */
    @Synchronized
    fun reset(context: Context) {
        refresh(context)
        save(context, _state.value.copy(used = 0, exhausted = false))
    }
}
