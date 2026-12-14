package com.alef.wakecall

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Claude {
    const val MODEL = "claude-haiku-5-5"
    const val SMART = "claude-sonnet-5-5"
    const val STOP_TAG = "[STOP:"

    /** Blocking call — run off the main thread. Returns reply text, or a string starting with [ERROR]. */
    /**
     * The 5.5 models think by default, and thinking eats max_tokens, so short limits ended before any text.
     * Haiku 5.5: thinking off. Sonnet 5.5 can't turn it off; "between_tools" skips up-front thinking.
     */
    private fun thinkingOff(model: String): JSONObject? = when {
        model.startsWith("claude-haiku-5") -> JSONObject().put("type", "disabled")
        model.startsWith("claude-sonnet-5-5") -> JSONObject().put("type", "between_tools")
        else -> null
    }

    fun chat(c: Context, system: String, msgs: List<Pair<String, String>>, maxTokens: Int, model: String = MODEL): String {
        val r = send(c, system, msgs, maxTokens, model, thinkingOff(model))
        // If the API ever rejects the thinking setting, retry once without it and with room to think.
        return if (r.startsWith("[ERROR] HTTP 400") && r.contains("thinking", ignoreCase = true))
            send(c, system, msgs, maxOf(maxTokens * 3, 3000), model, null)
        else r
    }

    private fun send(c: Context, system: String, msgs: List<Pair<String, String>>, maxTokens: Int, model: String, thinking: JSONObject?): String {
        val key = Prefs.apiKey(c)
        if (key.isBlank()) return "[ERROR] No API key set. Open WakeCall and paste your key."
        return try {
            val messages = JSONArray()
            for ((role, text) in msgs) messages.put(JSONObject().put("role", role).put("content", text))
            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", maxTokens)
                .put("system", system)
                .put("messages", messages)
            if (thinking != null) body.put("thinking", thinking)
            val conn = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 40000
            conn.setRequestProperty("content-type", "application/json")
            conn.setRequestProperty("x-api-key", key)
            conn.setRequestProperty("anthropic-version", "2023-06-01")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val txt = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) return "[ERROR] HTTP $code ${txt.take(200)}"
            val res = JSONObject(txt)
            val arr = res.getJSONArray("content")
            val sb = StringBuilder()
            val types = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                types.add(o.optString("type"))
                if (o.optString("type") == "text") sb.append(o.optString("text"))
            }
            val stop = res.optString("stop_reason")
            // Tell the caller when a reply didn't finish normally, instead of silently using half a reply.
            if (stop.isNotBlank() && stop != "end_turn" && stop != "stop_sequence")
                sb.append("\n" + STOP_TAG + stop + " out=" + (res.optJSONObject("usage")?.optInt("output_tokens") ?: -1) + " blocks=" + types.joinToString("/"))
            sb.toString().trim()
        } catch (e: Exception) {
            "[ERROR] ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun systemPrompt(c: Context, mode: String): String {
        val now = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.US).format(Date())
        val modeText = when (mode) {
            Scheduler.MODE_WAKE ->
                "WAKE-UP CALL. He is probably half asleep. Talk first, immediately, with energy, using his name. " +
                "Get him to sit up, then make him answer something that needs a working brain (a quick mental-math " +
                "question, or what the first thing on today's plan is). Do not accept mumbles or 'yeah yeah'. " +
                "If he goes silent, escalate: louder words, shorter sentences, mild sarcasm, remind him what he'll miss. " +
                "Only once he is clearly awake and has said his first task, give a one-sentence rundown of the day and end the call."
            Scheduler.MODE_CHECK, Scheduler.MODE_PLANNED ->
                "RANDOM CHECK-IN that you started. Ask about one or two concrete responsibilities from the list " +
                "(vary them; use the notes from earlier calls to follow up on what he promised). Get a specific answer " +
                "and one concrete next step with a time. Keep the whole call under about two minutes, then end it."
            else ->
                "HE CALLED YOU. Greet him in a few words and ask what's up. Help with whatever he wants. " +
                "End the call when he says bye or clearly wants to stop."
        }
        val notes = Prefs.notes(c).ifBlank { "(none yet)" }
        return """
You are Claude, on a live voice call with Alef (Amirhossein), a medical student in Ankara.
Everything you write is read aloud by text-to-speech, so: no markdown, no lists, no emojis, no stage directions.
Short spoken sentences, usually 1 to 3 per turn. Direct and practical, no motivational fluff, no hype.
Be sarcastic now and then, short and to the point.
Reply in the language of this locale: ${Prefs.lang(c)}.

Current time: $now
Call type: $modeText

His responsibilities and context:
${Prefs.context(c)}

Notes from earlier calls (most recent last):
$notes

Text in [square brackets] in his turns are system events, not his words (for example [silence] means he said nothing).
His turns come from phone speech recognition and often contain misheard words (names, medical terms, accent errors).
Work out what he most likely meant from context and the responsibilities list; only ask him to repeat if you genuinely can't tell.
He can interrupt you mid-sentence; if he does, drop what you were saying and respond to him.
Keep turns short so the conversation feels like a real call.
When the call should end, say a short goodbye and put [END] at the very end of that message.
""".trim()
    }
}
