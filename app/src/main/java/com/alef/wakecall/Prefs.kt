package com.alef.wakecall

import android.content.Context

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("wakecall", Context.MODE_PRIVATE)

    const val DEFAULT_CONTEXT =
        "3rd-year medical student at Atılım University, Ankara.\n" +
        "Works at Ebrişem Gallery on Saturdays and Sundays (runs their Instagram).\n" +
        "MED321 research project with Yasamin (Prader-Willi / Angelman, genomic imprinting).\n" +
        "Coaching his boss for a PhD exam.\n" +
        "Music project: Hamasé."

    fun apiKey(c: Context) = p(c).getString("apiKey", "") ?: ""
    fun setApiKey(c: Context, v: String) = p(c).edit().putString("apiKey", v.trim()).apply()

    fun wakeEnabled(c: Context) = p(c).getBoolean("wakeEnabled", false)
    fun setWakeEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean("wakeEnabled", v).apply()
    fun wakeHour(c: Context) = p(c).getInt("wakeHour", 7)
    fun wakeMin(c: Context) = p(c).getInt("wakeMin", 30)
    fun setWakeTime(c: Context, h: Int, m: Int) = p(c).edit().putInt("wakeHour", h).putInt("wakeMin", m).apply()

    fun checkEnabled(c: Context) = p(c).getBoolean("checkEnabled", false)
    fun setCheckEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean("checkEnabled", v).apply()
    fun checkStart(c: Context) = p(c).getInt("checkStart", 10)
    fun checkEnd(c: Context) = p(c).getInt("checkEnd", 22)
    fun checksPerDay(c: Context) = p(c).getInt("checksPerDay", 2)
    fun setCheckWindow(c: Context, start: Int, end: Int, perDay: Int) = p(c).edit()
        .putInt("checkStart", start.coerceIn(0, 23))
        .putInt("checkEnd", end.coerceIn(start.coerceIn(0, 23) + 1, 24))
        .putInt("checksPerDay", perDay.coerceIn(1, 8)).apply()

    fun lang(c: Context) = p(c).getString("lang", "en-US") ?: "en-US"
    fun setLang(c: Context, v: String) = p(c).edit().putString("lang", v).putString("voice", "").apply()

    fun context(c: Context) = p(c).getString("context", DEFAULT_CONTEXT) ?: DEFAULT_CONTEXT
    fun setContext(c: Context, v: String) = p(c).edit().putString("context", v.trim()).apply()

    fun voiceInterrupt(c: Context) = p(c).getBoolean("voiceInterrupt", true)
    fun setVoiceInterrupt(c: Context, on: Boolean) = p(c).edit().putBoolean("voiceInterrupt", on).apply()
    fun voice(c: Context) = p(c).getString("voice", "") ?: ""
    fun setVoice(c: Context, name: String) = p(c).edit().putString("voice", name).apply()

    fun geminiKey(c: Context) = p(c).getString("geminiKey", "") ?: ""
    fun setGeminiKey(c: Context, v: String) = p(c).edit().putString("geminiKey", v.trim()).apply()

    fun geminiVoiceOn(c: Context) = p(c).getBoolean("geminiVoiceOn2", false)
    fun setGeminiVoiceOn(c: Context, v: Boolean) = p(c).edit().putBoolean("geminiVoiceOn2", v).apply()
    fun geminiVoice(c: Context) = p(c).getString("geminiVoice", "Puck") ?: "Puck"
    fun setGeminiVoice(c: Context, v: String) = p(c).edit().putString("geminiVoice", v).apply()
    fun ttsExhausted(c: Context) = p(c).getString("ttsExhausted", "") ?: ""
    fun setTtsExhausted(c: Context, v: String) = p(c).edit().putString("ttsExhausted", v).apply()

    fun tasks(c: Context) = p(c).getString("tasks", "[]") ?: "[]"
    fun setTasks(c: Context, json: String) = p(c).edit().putString("tasks", json).apply()
    fun liveModel(c: Context) = p(c).getString("liveModel", "") ?: ""
    fun setLiveModel(c: Context, m: String) = p(c).edit().putString("liveModel", m).apply()

    fun snoozes(c: Context) = p(c).getInt("snoozes", 0)
    fun setSnoozes(c: Context, n: Int) = p(c).edit().putInt("snoozes", n).apply()

    fun notes(c: Context) = p(c).getString("notes", "") ?: ""
    fun addNote(c: Context, note: String) {
        val lines = (notes(c).lines().filter { it.isNotBlank() } + note.replace("\n", " ")).takeLast(15)
        p(c).edit().putString("notes", lines.joinToString("\n")).apply()
    }
    fun clearNotes(c: Context) = p(c).edit().putString("notes", "").apply()
}
