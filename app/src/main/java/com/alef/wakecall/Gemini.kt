package com.alef.wakecall

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Speech-to-text through the Gemini API (free tier works). */
object Gemini {
    private val MODELS = listOf("gemini-flash-lite-latest", "gemini-flash-latest", "gemini-2.5-flash")
    @Volatile private var workingModel: String? = null

    class Result(val text: String?, val error: String?)

    fun transcribe(c: Context, pcm: ShortArray): Result {
        val key = Prefs.geminiKey(c)
        if (key.isBlank()) return Result(null, "no Gemini key")
        val audio = Base64.encodeToString(Wav.encode(pcm), Base64.NO_WRAP)
        val vocab = Prefs.context(c).replace("\n", "; ")
        val prompt = "Transcribe this short voice message exactly as spoken. The speaker is Alef; he may mix " +
            "English, Persian and Turkish — write each word in the language it was spoken (Persian in Persian script). " +
            "Names and terms he may use: $vocab; Claude. " +
            "Return only the transcript, with no quotes or commentary. If there is no intelligible speech, return exactly [silence]."
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/wav").put("data", audio)))
            .put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("temperature", 0))
            .toString()

        var lastErr = "unknown error"
        val order = listOfNotNull(workingModel) + MODELS.filter { it != workingModel }
        for (model in order) {
            try {
                val conn = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    .openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.doOutput = true
                conn.connectTimeout = 10000; conn.readTimeout = 25000
                conn.setRequestProperty("content-type", "application/json")
                conn.setRequestProperty("x-goog-api-key", key)
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                val txt = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                if (code == 404) { lastErr = "model $model not found"; continue }
                if (code !in 200..299) return Result(null, "Gemini HTTP $code ${txt.take(150)}")
                workingModel = model
                val parts = JSONObject(txt).optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")
                val sb = StringBuilder()
                if (parts != null) for (i in 0 until parts.length()) sb.append(parts.getJSONObject(i).optString("text"))
                val t = sb.toString().trim()
                return if (t.isBlank() || t.contains("[silence]")) Result(null, null) else Result(t, null)
            } catch (e: Exception) {
                lastErr = "${e.javaClass.simpleName}: ${e.message}"
            }
        }
        return Result(null, lastErr)
    }
}
