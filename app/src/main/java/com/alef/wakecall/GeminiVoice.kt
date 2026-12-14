package com.alef.wakecall

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Natural voice through Gemini's free TTS models. Each model has a small daily free quota,
 * so we rotate through every TTS model the key can use and fall back to the phone voice when all are used up.
 */
object GeminiTts {
    /** Voices the Live API and the TTS models accept, with Google's one-word character. */
    val TRAITS = linkedMapOf(
        "Kore" to "firm", "Gacrux" to "mature", "Despina" to "smooth", "Sulafat" to "warm", "Erinome" to "clear",
        "Pulcherrima" to "forward", "Vindemiatrix" to "gentle", "Aoede" to "breezy", "Leda" to "youthful",
        "Autonoe" to "bright", "Callirrhoe" to "easy-going", "Laomedeia" to "upbeat", "Achernar" to "soft",
        "Zephyr" to "bright", "Puck" to "upbeat", "Charon" to "informative", "Fenrir" to "excitable", "Orus" to "firm",
        "Enceladus" to "breathy", "Iapetus" to "clear", "Umbriel" to "easy-going", "Algieba" to "smooth",
        "Algenib" to "gravelly", "Rasalgethi" to "informative", "Alnilam" to "firm", "Schedar" to "even",
        "Achird" to "friendly", "Zubenelgenubi" to "casual", "Sadachbia" to "lively", "Sadaltager" to "knowledgeable",
    )
    val VOICES = TRAITS.keys.toList()

    class Audio(val pcm: ByteArray, val rate: Int)

    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
    private val FALLBACK_MODELS = listOf("gemini-3.1-flash-tts-preview", "gemini-2.5-flash-preview-tts")
    @Volatile private var models: List<String>? = null

    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun discover(key: String): List<String> {
        models?.let { return it }
        val found = try {
            val conn = URL("$BASE/models?pageSize=200").openConnection() as HttpURLConnection
            conn.connectTimeout = 8000; conn.readTimeout = 10000
            conn.setRequestProperty("x-goog-api-key", key)
            if (conn.responseCode != 200) emptyList() else {
                val arr = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONArray("models") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it) }
                    .filter { m ->
                        val n = m.optString("name")
                        val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
                        n.contains("tts") && !n.contains("pro") && methods.contains("generateContent")
                    }
                    .map { it.optString("name").removePrefix("models/") }
                    // Full Flash before Lite, newest first.
                    .sortedWith(compareBy<String> { it.contains("lite") }.thenByDescending { it })
            }
        } catch (_: Exception) { emptyList() }
        val list = if (found.isEmpty()) FALLBACK_MODELS else found
        models = list
        return list
    }

    private fun exhausted(c: Context): MutableSet<String> {
        val raw = Prefs.ttsExhausted(c)
        val date = raw.substringBefore("|")
        if (date != today()) return mutableSetOf()
        return raw.substringAfter("|", "").split(",").filter { it.isNotBlank() }.toMutableSet()
    }

    private fun markExhausted(c: Context, model: String) {
        val set = exhausted(c); set.add(model)
        Prefs.setTtsExhausted(c, today() + "|" + set.joinToString(","))
    }

    /** Number of TTS models still usable today (each ~10 lines on the free tier). */
    fun modelsLeftToday(c: Context): Int {
        val key = Prefs.geminiKey(c)
        val all = models ?: return -1
        if (key.isBlank()) return 0
        return all.count { it !in exhausted(c) }
    }

    /** Blocking. Returns audio, or null if every model is out of quota / failing (use the phone voice). */
    fun synthesize(c: Context, text: String, style: String): Audio? {
        val key = Prefs.geminiKey(c)
        if (key.isBlank() || text.isBlank()) return null
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
                .put(JSONObject().put("text", text)))))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                    .put("prebuiltVoiceConfig", JSONObject().put("voiceName", Prefs.geminiVoice(c))))))
            .toString()
        val skip = exhausted(c)
        for (model in discover(key)) {
            if (model in skip) continue
            try {
                val conn = URL("$BASE/models/$model:generateContent").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.doOutput = true
                conn.connectTimeout = 8000; conn.readTimeout = 25000
                conn.setRequestProperty("content-type", "application/json")
                conn.setRequestProperty("x-goog-api-key", key)
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                val txt = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                if (code == 429) {
                    // Daily quota gone: skip this model until tomorrow. Per-minute: just try the next one.
                    if (txt.contains("PerDay", ignoreCase = true) || txt.contains("per day", ignoreCase = true)) markExhausted(c, model)
                    continue
                }
                if (code == 404 || code == 400) { markExhausted(c, model); continue }
                if (code !in 200..299) continue
                val part = JSONObject(txt).optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                val inline = part?.optJSONObject("inlineData") ?: part?.optJSONObject("inline_data") ?: continue
                val mime = inline.optString("mimeType", inline.optString("mime_type", ""))
                val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
                val pcm = Base64.decode(inline.optString("data"), Base64.DEFAULT)
                if (pcm.isEmpty()) continue
                return Audio(pcm, rate)
            } catch (_: Exception) {
                continue
            }
        }
        return null
    }

    fun style(mode: String) = when (mode) {
        Scheduler.MODE_WAKE -> "Say this like a friend waking someone up on a phone call: loud, energetic, a bit teasing, natural pace:"
        else -> "Say this naturally, like a sharp friend on a phone call: relaxed, direct, slightly dry humour:"
    }
}

/** Plays 16-bit mono PCM as call audio (so the echo canceller can remove it from the mic). */
class PcmPlayer {
    @Volatile private var track: AudioTrack? = null
    @Volatile private var gen = 0

    fun play(a: GeminiTts.Audio, onStart: () -> Unit, onDone: () -> Unit) {
        stop()
        val g = ++gen
        Thread {
            var t: AudioTrack? = null
            try {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                val fmt = AudioFormat.Builder().setSampleRate(a.rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                val minB = AudioTrack.getMinBufferSize(a.rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                t = AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(fmt)
                    .setBufferSizeInBytes(max(minB, 16384)).setTransferMode(AudioTrack.MODE_STREAM).build()
                track = t
                t.play()
                onStart()
                var off = 0
                while (off < a.pcm.size && gen == g) {
                    val n = t.write(a.pcm, off, min(8192, a.pcm.size - off))
                    if (n <= 0) break
                    off += n
                }
                val frames = a.pcm.size / 2
                while (gen == g && t.playbackHeadPosition < frames) Thread.sleep(20)
            } catch (_: Exception) {
            } finally {
                try { t?.stop() } catch (_: Exception) { }
                try { t?.release() } catch (_: Exception) { }
                if (track === t) track = null
            }
            if (gen == g) onDone()
        }.start()
    }

    fun stop() {
        gen++
        try { track?.pause(); track?.flush() } catch (_: Exception) { }
    }
}
