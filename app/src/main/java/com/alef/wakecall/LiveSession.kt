package com.alef.wakecall

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/** Which Gemini models can talk live with this key, best first. */
object LiveModels {
    @Volatile private var cached: List<String>? = null

    /** Blocking. */
    fun find(c: Context): List<String> {
        cached?.let { return it }
        val key = Prefs.geminiKey(c)
        if (key.isBlank()) return emptyList()
        val list = try {
            val conn = URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=300").openConnection() as HttpURLConnection
            conn.connectTimeout = 8000; conn.readTimeout = 10000
            conn.setRequestProperty("x-goog-api-key", key)
            if (conn.responseCode != 200) emptyList() else {
                val arr = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONArray("models") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it) }
                    .filter { it.optJSONArray("supportedGenerationMethods")?.toString()?.contains("bidiGenerateContent") == true }
                    .map { it.optString("name").removePrefix("models/") }
                    .filter { n -> listOf("translate", "transcribe", "tts", "embedding", "image", "lyria", "robotics").none { n.contains(it) } }
                    .sortedWith(compareBy<String> { it.contains("thinking") }   // slower
                        .thenByDescending { version(it) }
                        .thenBy { !it.contains("live") && !it.contains("audio") })
            }
        } catch (_: Exception) { emptyList() }
        val saved = Prefs.liveModel(c)
        val ordered = if (saved.isNotBlank() && saved in list) listOf(saved) + list.filter { it != saved } else list
        if (ordered.isNotEmpty()) cached = ordered
        return ordered
    }

    private fun version(name: String): Double = Regex("(\\d+(?:\\.\\d+)?)").find(name)?.value?.toDoubleOrNull() ?: 0.0
}

/**
 * A live talk with Gemini without any call around it, for the face-to-face review.
 * All callbacks arrive on the main thread. The app stays in charge: it hands over one card at a time.
 */
class LiveSession(private val c: Context, private val instructions: String, private val tools: JSONArray, private val cb: Callbacks) {

    interface Callbacks {
        fun onReady()
        fun onSaid(piece: String)
        fun onHeard(piece: String)
        /** Call reply (once) with what the voice gets back. */
        fun onTool(name: String, args: JSONObject, reply: (JSONObject) -> Unit)
        fun onTurnEnd()
        fun onFailed(why: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().connectTimeout(6, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var closed = false
    @Volatile private var ready = false
    @Volatile private var drop = false       // he tapped: ignore the rest of her sentence
    @Volatile private var generating = false
    @Volatile var muted = false
    private var pending: String? = null
    private var player: LivePlayer? = null
    private var mic: LiveMic? = null
    private var models: List<String> = emptyList()
    private var idx = 0

    fun isSpeaking() = player?.isPlaying() == true

    fun start(first: String) {
        Thread {
            val m = LiveModels.find(c)
            main.post { if (closed) return@post; models = m; if (m.isEmpty()) fail("Gemini can't be reached") else connect(first) }
        }.start()
        main.postDelayed({ if (!ready && !closed) fail("Gemini didn't answer") }, 14_000)
    }

    private fun fail(why: String) { if (closed) return; close(); cb.onFailed(why) }

    private fun connect(first: String) {
        if (closed) return
        val model = models.getOrNull(idx) ?: return fail("no live voice available")
        val req = Request.Builder().url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=${Prefs.geminiKey(c)}").build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            private fun mine(w: WebSocket) = w === ws && !closed
            override fun onOpen(webSocket: WebSocket, response: Response) { if (mine(webSocket)) webSocket.send(setup(model)) }
            override fun onMessage(webSocket: WebSocket, text: String) { if (mine(webSocket)) try { handle(webSocket, text, model, first) } catch (_: Exception) { } }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); lost(webSocket) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket)
            private fun lost(w: WebSocket) {
                if (!mine(w)) return
                ws = null
                main.post { if (closed) return@post; if (!ready) { idx++; connect(first) } else fail("the connection dropped") }
            }
        })
    }

    private fun setup(model: String) = JSONObject().put("setup", JSONObject()
        .put("model", "models/$model")
        .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
            .put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", Prefs.geminiVoice(c))))))
        .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instructions))))
        .put("tools", tools)
        .put("inputAudioTranscription", JSONObject()).put("outputAudioTranscription", JSONObject())).toString()

    private fun handle(w: WebSocket, raw: String, model: String, first: String) {
        val msg = JSONObject(raw)
        if (msg.has("setupComplete")) {
            ready = true
            Prefs.setLiveModel(c, model)
            main.post { begin(w, first) }
            return
        }
        msg.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted")) { player?.flush(); turnOver() }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                generating = true
                for (i in 0 until parts.length()) {
                    val d = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                    if (!drop) player?.write(Base64.decode(d.optString("data"), Base64.DEFAULT))
                }
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { t -> main.post { if (!closed) cb.onHeard(t) } }
            if (!drop) sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { t -> main.post { if (!closed) cb.onSaid(t) } }
            if (sc.optBoolean("generationComplete") || sc.optBoolean("turnComplete")) turnOver()
            if (sc.optBoolean("turnComplete")) main.post { if (!closed) cb.onTurnEnd() }
        }
        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val call = calls.getJSONObject(i)
                main.post {
                    if (closed) return@post
                    cb.onTool(call.optString("name"), call.optJSONObject("args") ?: JSONObject()) { res -> if (!closed) w.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(
                        JSONObject().put("id", call.optString("id")).put("name", call.optString("name")).put("response", res)))).toString()) }
                }
            }
        }
    }

    private fun turnOver() {
        generating = false; drop = false
        main.post { pending?.let { p -> pending = null; send(p) } }
    }

    private fun begin(w: WebSocket, first: String) {
        if (closed) return
        player = LivePlayer()
        val m = LiveMic(onChunk = { pcm ->
            if (!closed && ws === w && !muted) w.send(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject()
                .put("mimeType", "audio/pcm;rate=16000").put("data", Base64.encodeToString(pcm, Base64.NO_WRAP)))).toString())
        }, onLevel = { })
        mic = m
        if (!m.start()) { fail("the microphone is busy"); return }
        w.send(JSONObject().put("clientContent", JSONObject().put("turns", JSONArray().put(JSONObject().put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", first))))).put("turnComplete", true)).toString())
        cb.onReady()
    }

    private fun send(text: String) { ws?.send(JSONObject().put("realtimeInput", JSONObject().put("text", text)).toString()) }

    /** Stop her sentence right now and tell her what happened on the screen. */
    fun cutIn(note: String) {
        if (closed) return
        player?.flush()
        if (generating) {
            drop = true; pending = note
            // If the end of her turn never arrives, don't wait forever.
            main.postDelayed({ if (pending === note && !closed) { pending = null; drop = false; send(note) } }, 1_500)
        } else send(note)
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        val m = mic; val p = player; mic = null; player = null
        try { ws?.close(1000, "bye") } catch (_: Exception) { }
        ws = null
        Thread { try { m?.stop() } catch (_: Exception) { }; try { p?.release() } catch (_: Exception) { } }.start()
    }
}
