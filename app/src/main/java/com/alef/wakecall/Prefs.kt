package com.alef.wakecall

import android.content.Context

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("wakecall", Context.MODE_PRIVATE)

    const val DEFAULT_CONTEXT =
        "3rd-year medical student at Atılım University, Ankara.\n" +
        "Works at Ebrişem Gallery on Saturdays and Sundays (runs their Instagram).\n" +
        "MED321 research project with Yasamin (Prader-Willi / Angelman, genomic imprinting).\n" +
        "Coaching his boss for a PhD exam.\n" +
        "Music project: Hamasé.\n" +
        "(Edit this list anytime.)"

    fun apiKey(c: Context) = p(c).getString("apiKey", "") ?: ""
    fun wakeEnabled(c: Context) = p(c).getBoolean("wakeEnabled", false)
    fun wakeHour(c: Context) = p(c).getInt("wakeHour", 7)
    fun wakeMin(c: Context) = p(c).getInt("wakeMin", 30)
    fun checkEnabled(c: Context) = p(c).getBoolean("checkEnabled", false)
    fun checkStart(c: Context) = p(c).getInt("checkStart", 10)
    fun checkEnd(c: Context) = p(c).getInt("checkEnd", 22)
    fun checksPerDay(c: Context) = p(c).getInt("checksPerDay", 2)
    fun lang(c: Context) = p(c).getString("lang", "en-US") ?: "en-US"
    fun context(c: Context) = p(c).getString("context", DEFAULT_CONTEXT) ?: DEFAULT_CONTEXT
    fun voiceInterrupt(c: Context) = p(c).getBoolean("voiceInterrupt", true)
    fun setVoiceInterrupt(c: Context, on: Boolean) = p(c).edit().putBoolean("voiceInterrupt", on).apply()
    fun voice(c: Context) = p(c).getString("voice", "") ?: ""
    fun setVoice(c: Context, name: String) = p(c).edit().putString("voice", name).apply()
    fun notes(c: Context) = p(c).getString("notes", "") ?: ""

    fun save(
        c: Context, apiKey: String, wakeEnabled: Boolean, wakeHour: Int, wakeMin: Int,
        checkEnabled: Boolean, checkStart: Int, checkEnd: Int, checksPerDay: Int,
        lang: String, context: String
    ) {
        p(c).edit()
            .putString("apiKey", apiKey.trim())
            .putBoolean("wakeEnabled", wakeEnabled)
            .putInt("wakeHour", wakeHour).putInt("wakeMin", wakeMin)
            .putBoolean("checkEnabled", checkEnabled)
            .putInt("checkStart", checkStart).putInt("checkEnd", checkEnd)
            .putInt("checksPerDay", checksPerDay)
            .putString("lang", lang.trim().ifBlank { "en-US" })
            .putString("context", context)
            .apply()
    }

    fun addNote(c: Context, note: String) {
        val lines = (notes(c).lines().filter { it.isNotBlank() } + note.replace("\n", " ")).takeLast(15)
        p(c).edit().putString("notes", lines.joinToString("\n")).apply()
    }

    fun clearNotes(c: Context) = p(c).edit().putString("notes", "").apply()
}
