package com.alef.wakecall

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

object Voices {
    const val RATE = 1.05f

    /** Installed voices for the chosen language, best first (online/high-quality voices rank higher). */
    fun candidates(c: Context, tts: TextToSpeech): List<Voice> {
        val lang = Locale.forLanguageTag(Prefs.lang(c)).language
        val all = try { tts.voices ?: emptySet() } catch (_: Exception) { emptySet<Voice>() }
        return all
            .filter { it.locale.language == lang }
            .filter { !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
            .sortedWith(
                compareByDescending<Voice> { it.quality }
                    .thenByDescending { it.isNetworkConnectionRequired }
                    .thenBy { it.name }
            )
    }

    fun label(v: Voice): String {
        val online = if (v.isNetworkConnectionRequired) "online · more natural" else "offline"
        val q = when {
            v.quality >= Voice.QUALITY_VERY_HIGH -> "very high"
            v.quality >= Voice.QUALITY_HIGH -> "high"
            else -> "normal"
        }
        return "${v.name}  ($online, $q)"
    }

    /** Use the saved voice, or the best available one. */
    fun apply(c: Context, tts: TextToSpeech) {
        try {
            val saved = Prefs.voice(c)
            val all = tts.voices ?: emptySet()
            val v = all.firstOrNull { it.name == saved } ?: candidates(c, tts).firstOrNull()
            if (v != null) tts.voice = v
            tts.setSpeechRate(RATE)
        } catch (_: Exception) { }
    }
}
