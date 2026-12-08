package com.alef.wakecall

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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

/**
 * Real-time voice call through the Gemini Live API (free tier), directed by Claude (Manager).
 * If Live can't connect, falls back to the classic Claude call screen.
 */
class LiveCallActivity : Activity() {

    companion object {
        private const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val MAX_CALL_MS = 12 * 60_000L
        @Volatile private var cachedModels: List<String>? = null
    }

    private lateinit var mode: String
    private var test = false
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var meter: TextView
    private lateinit var log: TextView
    private lateinit var scroll: ScrollView

    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var ended = false
    @Volatile private var setupDone = false
    @Volatile private var dropModelAudio = false
    @Volatile private var endRequested = false
    private var allowVoiceInterrupt = true

    private var player: LivePlayer? = null
    private var mic: LiveMic? = null
    private var models: List<String> = emptyList()
    private var modelIdx = 0
    private var instructions = ""

    private val turns = mutableListOf<Pair<String, StringBuilder>>() // "Alef"/"Voice"
    @Volatile private var transcriptSnapshot = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mode = intent.getStringExtra("mode") ?: Scheduler.MODE_CALL
        test = intent.getBooleanExtra("test", false)
        allowVoiceInterrupt = Prefs.voiceInterrupt(this)
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        buildUi()

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fallbackClassic("no microphone permission"); return
        }
        AudioRoute.enterCall(this)
        if (mode == Scheduler.MODE_WAKE) AudioRoute.maxCallVolume(this)
        status.text = "Claude is preparing the call…"

        val app = applicationContext
        Thread {
            val brief = if (Prefs.apiKey(app).isNotBlank()) Manager.awaitBrief(app, mode) else ""
            val found = discoverModels(Prefs.geminiKey(app))
            main.post {
                if (ended) return@post
                instructions = Manager.voiceInstructions(this, mode, brief.ifBlank { "Follow his lead." })
                models = found
                if (models.isEmpty()) fallbackClassic("no Gemini Live model available for this key")
                else connect()
            }
        }.start()
        main.postDelayed({ if (!ended) { append("[time limit reached]"); hangUp(normal = true) } }, MAX_CALL_MS)
    }

    // ---------- UI ----------

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0E1013"))
            setPadding(40, 70, 40, 40)
        }
        root.addView(TextView(this).apply {
            text = "Claude"; setTextColor(Color.WHITE); textSize = 34f; gravity = Gravity.CENTER
        })
        status = TextView(this).apply {
            setTextColor(Color.parseColor("#80CBC4")); textSize = 15f; gravity = Gravity.CENTER
            setPadding(0, 8, 0, 4)
        }
        root.addView(status)
        meter = TextView(this).apply {
            setTextColor(Color.parseColor("#5F6368")); textSize = 12f; gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.MONOSPACE; setPadding(0, 0, 0, 20)
        }
        root.addView(meter)
        log = TextView(this).apply { setTextColor(Color.LTGRAY); textSize = 16f }
        scroll = ScrollView(this).apply { addView(log) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val hang = Button(this).apply {
            text = if (mode == Scheduler.MODE_WAKE) "Hold to hang up" else "Hang up"
            setBackgroundColor(Color.parseColor("#C62828")); setTextColor(Color.WHITE); textSize = 18f
        }
        if (mode == Scheduler.MODE_WAKE) {
            hang.setOnClickListener { Toast.makeText(this, "Hold the button to hang up", Toast.LENGTH_SHORT).show() }
            hang.setOnLongClickListener { hangUp(normal = false); true }
        } else hang.setOnClickListener { hangUp(normal = false) }
        root.addView(hang, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 170).apply { topMargin = 24 })
        val tap = android.view.View.OnClickListener { tapInterrupt() }
        root.setOnClickListener(tap); scroll.setOnClickListener(tap); log.setOnClickListener(tap)
        setContentView(root)
    }

    private fun append(line: String) {
        log.append(line + "\n\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun addTranscript(who: String, piece: String) {
        if (piece.isBlank()) return
        val last = turns.lastOrNull()
        if (last != null && last.first == who) last.second.append(piece)
        else turns.add(who to StringBuilder(piece.trimStart()))
        transcriptSnapshot = transcriptText()
        log.text = turns.joinToString("\n\n") { "${if (it.first == "Alef") "You" else "Claude"}: ${it.second.toString().trim()}" }
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun transcriptText() =
        turns.joinToString("\n") { "${it.first}: ${it.second.toString().trim()}" }

    // ---------- Gemini Live ----------

    private fun discoverModels(key: String): List<String> {
        cachedModels?.let { return it }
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
                    .filter { n -> listOf("translate", "transcribe", "tts", "embedding", "image", "lyria", "robotics")
                        .none { n.contains(it) } }
                    .sortedWith(compareBy<String> { it.contains("thinking") }   // slower
                        .thenByDescending { version(it) }
                        .thenBy { !it.contains("live") && !it.contains("audio") })
            }
        } catch (_: Exception) { emptyList() }
        val saved = Prefs.liveModel(this)
        val ordered = if (saved.isNotBlank() && saved in list) listOf(saved) + list.filter { it != saved } else list
        if (ordered.isNotEmpty()) cachedModels = ordered
        return ordered
    }

    private fun version(name: String): Double =
        Regex("(\\d+(?:\\.\\d+)?)").find(name)?.value?.toDoubleOrNull() ?: 0.0

    private fun connect() {
        if (ended) return
        if (modelIdx >= models.size) { fallbackClassic("couldn't connect to Gemini Live"); return }
        val model = models[modelIdx]
        status.text = "Connecting…"
        setupDone = false
        val req = Request.Builder().url("$WS_URL?key=${Prefs.geminiKey(this)}").build()
        ws = http.newWebSocket(req, Listener(model))
    }

    private fun setupMessage(model: String): String {
        val tools = JSONArray().put(JSONObject().put("functionDeclarations", JSONArray()
            .put(JSONObject()
                .put("name", "end_call")
                .put("description", "Hang up the phone call. Call this right after saying goodbye.")
                .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()
                    .put("reason", JSONObject().put("type", "STRING")))))
            .put(JSONObject()
                .put("name", "ask_manager")
                .put("description", "Ask Claude, the behind-the-scenes manager, a question that needs careful thinking, planning, or accurate facts. Returns the answer to relay.")
                .put("parameters", JSONObject().put("type", "OBJECT")
                    .put("properties", JSONObject().put("question", JSONObject().put("type", "STRING")))
                    .put("required", JSONArray().put("question"))))))
        val setup = JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                    .put("prebuiltVoiceConfig", JSONObject().put("voiceName", Prefs.geminiVoice(this))))))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", instructions))))
            .put("tools", tools)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
        return JSONObject().put("setup", setup).toString()
    }

    private inner class Listener(private val model: String) : WebSocketListener() {
        private fun mine(w: WebSocket) = w === ws

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!mine(webSocket)) return
            webSocket.send(setupMessage(model))
        }

        override fun onMessage(webSocket: WebSocket, text: String) { if (mine(webSocket)) handle(webSocket, text) }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { if (mine(webSocket)) handle(webSocket, bytes.utf8()) }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            lost(webSocket, "closed ($code) $reason")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, "closed ($code) $reason")

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            lost(webSocket, t.message ?: t.javaClass.simpleName)

        private fun lost(webSocket: WebSocket, why: String) {
            if (!mine(webSocket) || ended) return
            ws = null
            main.post {
                if (ended) return@post
                if (!setupDone) { modelIdx++; connect() }          // try the next model
                else { append("[connection ended: ${why.take(80)}]"); hangUp(normal = endRequested) }
            }
        }
    }

    private fun handle(w: WebSocket, raw: String) {
        val msg = try { JSONObject(raw) } catch (_: Exception) { return }

        if (msg.has("setupComplete")) {
            setupDone = true
            Prefs.setLiveModel(this, models.getOrNull(modelIdx) ?: "")
            main.post { onConnected(w) }
            return
        }

        msg.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted")) {
                player?.flush()
                dropModelAudio = false
            }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val inline = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                    if (!dropModelAudio) player?.write(Base64.decode(inline.optString("data"), Base64.DEFAULT))
                }
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.let { t -> main.post { addTranscript("Alef", t) } }
            sc.optJSONObject("outputTranscription")?.optString("text")?.let { t -> main.post { addTranscript("Voice", t) } }
            if (sc.optBoolean("turnComplete")) {
                dropModelAudio = false
                main.post { if (!ended) status.text = "Listening… (talk or tap to interrupt)" }
                if (endRequested) main.post { hangUpWhenQuiet() }
            }
        }

        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val call = calls.getJSONObject(i)
                val id = call.optString("id")
                val name = call.optString("name")
                when (name) {
                    "end_call" -> {
                        endRequested = true
                        sendToolResponse(w, id, name, JSONObject().put("ok", true))
                        main.post { hangUpWhenQuiet() }
                    }
                    "ask_manager" -> {
                        val q = call.optJSONObject("args")?.optString("question") ?: ""
                        main.post { status.text = "Asking Claude…" }
                        val app = applicationContext
                        val sofar = transcriptSnapshot
                        Thread {
                            val a = Manager.answer(app, q, sofar)
                            sendToolResponse(w, id, name, JSONObject().put("answer", a))
                        }.start()
                    }
                    else -> sendToolResponse(w, id, name, JSONObject().put("error", "unknown function"))
                }
            }
        }
    }

    private fun sendToolResponse(w: WebSocket, id: String, name: String, response: JSONObject) {
        val msg = JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray()
            .put(JSONObject().put("id", id).put("name", name).put("response", response))))
        w.send(msg.toString())
    }

    private fun onConnected(w: WebSocket) {
        if (ended) return
        status.text = "Connected"
        player = LivePlayer()
        val started = LiveMic(
            onChunk = { pcm ->
                if (!ended && ws === w) {
                    // Echo guard: if talking-to-interrupt is off, don't send the mic while Claude speaks.
                    if (allowVoiceInterrupt || player?.isPlaying() != true) {
                        w.send(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject()
                            .put("mimeType", "audio/pcm;rate=16000")
                            .put("data", Base64.encodeToString(pcm, Base64.NO_WRAP)))).toString())
                    }
                }
            },
            onLevel = { lvl -> main.post { showLevel(lvl) } }
        ).let { m -> mic = m; m.start() }
        if (!started) { append("[microphone unavailable]") }
        // Ask the voice to start talking right away.
        w.send(JSONObject().put("clientContent", JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", "[The call just connected. Start talking now.]")))))
            .put("turnComplete", true)).toString())
    }

    private fun showLevel(lvl: Int) {
        if (ended) return
        val bars = (lvl / 200).coerceIn(0, 16)
        meter.text = "mic " + "▮".repeat(bars) + "▯".repeat(16 - bars)
    }

    private fun tapInterrupt() {
        if (ended || player?.isPlaying() != true) return
        player?.flush()
        dropModelAudio = true // ignore the rest of this reply
        status.text = "Listening…"
    }

    // ---------- ending ----------

    private fun hangUpWhenQuiet(waited: Int = 0) {
        if (ended) return
        if (player?.isPlaying() == true && waited < 15_000) {
            main.postDelayed({ hangUpWhenQuiet(waited + 300) }, 300)
        } else {
            main.postDelayed({ hangUp(normal = true) }, 400)
        }
    }

    private fun stopAudio() {
        try { mic?.stop() } catch (_: Exception) { }
        try { player?.release() } catch (_: Exception) { }
        mic = null; player = null
        try { ws?.close(1000, "bye") } catch (_: Exception) { }
        ws = null
        AudioRoute.leaveCall(this)
    }

    /** normal = the conversation ended properly (Claude/the voice hung up). */
    private fun hangUp(normal: Boolean) {
        if (ended) return
        ended = true
        main.removeCallbacksAndMessages(null)
        stopAudio()
        if (mode == Scheduler.MODE_WAKE) {
            if (normal) Scheduler.cancelSnooze(this)
            else if (Scheduler.snoozeWake(this, 5, test))
                Toast.makeText(this, "Hung up early. Calling back in 5 min.", Toast.LENGTH_LONG).show()
        }
        val transcript = transcriptText()
        val app = applicationContext
        val m = mode
        if (Prefs.apiKey(app).isNotBlank()) Thread { Manager.review(app, m, transcript) }.start()
        finish()
    }

    /** Live didn't work: continue the same call on the classic Claude screen. */
    private fun fallbackClassic(why: String) {
        if (ended) return
        ended = true
        main.removeCallbacksAndMessages(null)
        stopAudio()
        Toast.makeText(this, "Live voice unavailable ($why). Using classic call.", Toast.LENGTH_LONG).show()
        startActivity(Intent(this, CallActivity::class.java).putExtra("mode", mode).putExtra("test", test))
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (mode == Scheduler.MODE_WAKE) Toast.makeText(this, "Nice try. Hold 'hang up'.", Toast.LENGTH_SHORT).show()
        else hangUp(normal = false)
    }

    override fun onDestroy() {
        if (!ended) { ended = true; stopAudio() }
        super.onDestroy()
    }
}
