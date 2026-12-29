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
    private var endReason = ""
    private var reconnects = 0
    private var allowVoiceInterrupt = true

    private var player: LivePlayer? = null
    private var mic: LiveMic? = null
    private var models: List<String> = emptyList()
    private var modelIdx = 0
    private var instructions = ""

    /** Main thread only: the socket thread must post here, or a hang-up can crash the call. */
    private val turns = mutableListOf<Pair<String, StringBuilder>>() // "Alef"/"Voice"
    private lateinit var silence: Logic.Silence
    @Volatile private var toolsRunning = 0
    private fun realReplies() = turns.count { it.first == "Alef" && Logic.isRealReply(it.second.toString()) }
    @Volatile private var transcriptSnapshot = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mode = intent.getStringExtra("mode") ?: Scheduler.MODE_CALL
        // Opened from one of her texts: this talk replaces the call that would have followed.
        intent.getStringExtra("reason")?.let { Prefs.setCurrentReason(this, it); Nudge.answered(this) }
        test = intent.getBooleanExtra("test", false)
        allowVoiceInterrupt = Prefs.voiceInterrupt(this)
        // A quiz gets more thinking time.
        silence = if (Manager.isSpar(this, mode)) Logic.Silence(false, 60_000L) else Logic.Silence(mode == Scheduler.MODE_WAKE)
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        buildUi()

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fallbackClassic("no microphone permission"); return
        }
        AudioRoute.enterCall(this)
        if (mode == Scheduler.MODE_WAKE) AudioRoute.maxCallVolume(this)
        applySpeaker(mode == Scheduler.MODE_WAKE)
        status.text = "Connecting…"

        val app = applicationContext
        Thread {
            val brief = if (Prefs.apiKey(app).isNotBlank()) Manager.awaitBrief(app, mode) else ""
            val found = LiveModels.find(app)
            main.post {
                if (ended) return@post
                instructions = Manager.voiceInstructions(this, mode, brief.ifBlank { "Follow his lead." })
                models = found
                if (models.isEmpty()) fallbackClassic("no Gemini Live model available for this key")
                else connect()
            }
        }.start()
        // A wake-up can't wait for a dead connection: no voice after 20 s means the alarm that needs no internet.
        if (mode == Scheduler.MODE_WAKE) main.postDelayed({ if (!ended && connectedAt == 0L) fallbackClassic("Gemini didn't answer") }, 20_000)
        main.postDelayed({
            if (!ended) {
                // Running out of time while he's silent (or never really answered) is a failed wake-up: call back.
                val asleep = mode == Scheduler.MODE_WAKE && (silence.stage > 0 || realReplies() < 2)
                endReason = if (asleep) "time limit (12 min), he went silent: not awake" else "time limit (12 min)"
                if (asleep && !test) Mind.slip(this, "wake-up failed, fell asleep on the call")
                hangUp(normal = !asleep)
            }
        }, MAX_CALL_MS)
    }

    // ---------- UI ----------

    // ---------- phone-call style UI ----------

    private var speakerOn = false
    @Volatile private var muted = false
    private var connectedAt = 0L
    private var proximity: android.os.PowerManager.WakeLock? = null
    private lateinit var timerView: TextView
    private lateinit var speakerBtn: TextView
    private lateinit var muteBtn: TextView
    private lateinit var captionsBtn: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun circle(color: Int) = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(color)
    }

    /** A round call button with a label under it. Returns the circle (for state colouring). */
    private fun callButton(parent: LinearLayout, icon: String, label: String, onClick: () -> Unit): TextView {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val c = TextView(this).apply {
            text = icon; textSize = 24f; gravity = Gravity.CENTER
            background = circle(Color.parseColor("#2A2F38"))
            setOnClickListener { onClick() }
        }
        col.addView(c, LinearLayout.LayoutParams(dp(68), dp(68)))
        col.addView(TextView(this).apply {
            text = label; textSize = 13f; setTextColor(Color.parseColor("#C9CDD3")); gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        })
        parent.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return c
    }

    private fun setOn(btn: TextView, on: Boolean) {
        btn.background = circle(Color.parseColor(if (on) "#E8EAED" else "#2A2F38"))
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#241D55"), Color.parseColor("#13122E"), Color.parseColor("#0C0D16")))
            setPadding(dp(24), dp(56), dp(24), dp(36))
        }
        window.statusBarColor = Color.parseColor("#241D55")
        window.navigationBarColor = Color.parseColor("#0C0D16")

        root.addView(TextView(this).apply {
            text = "ATHENA"; textSize = 30f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            letterSpacing = 0.25f; typeface = android.graphics.Typeface.DEFAULT_BOLD
            holdTargets.add(this)
        })
        timerView = TextView(this).apply {
            text = when (mode) {
                Scheduler.MODE_WAKE -> "Wake-up call"
                Scheduler.MODE_CALL -> "Calling…"
                else -> "Check-in"
            }
            textSize = 16f; setTextColor(Color.parseColor("#B9B2F5")); gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        root.addView(timerView)
        status = TextView(this).apply {
            textSize = 13f; setTextColor(Color.parseColor("#E8C07A")); gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        root.addView(status)
        meter = TextView(this).apply { visibility = android.view.View.GONE }
        root.addView(meter)

        // Middle: avatar, or live captions when turned on. Tap = interrupt.
        val middle = android.widget.FrameLayout(this)
        // Owl with a slow breathing halo; tap = interrupt.
        val avatar = android.widget.FrameLayout(this).apply { setOnClickListener { tapInterrupt() } }
        val halo = android.view.View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                gradientType = android.graphics.drawable.GradientDrawable.RADIAL_GRADIENT
                gradientRadius = dp(110).toFloat()
                colors = intArrayOf(Color.parseColor("#889B8CFF"), Color.parseColor("#229B8CFF"), Color.TRANSPARENT)
            }
        }
        avatar.addView(halo, android.widget.FrameLayout.LayoutParams(dp(220), dp(220), Gravity.CENTER))
        avatar.addView(android.widget.ImageView(this).apply {
            setImageResource(R.drawable.athena_owl)
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            background = circle(Color.parseColor("#1F1D3A"))
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }, android.widget.FrameLayout.LayoutParams(dp(150), dp(150), Gravity.CENTER))
        val breathe = android.animation.ObjectAnimator.ofPropertyValuesHolder(halo,
            android.animation.PropertyValuesHolder.ofFloat(android.view.View.ALPHA, 0.4f, 1f),
            android.animation.PropertyValuesHolder.ofFloat(android.view.View.SCALE_X, 0.88f, 1.08f),
            android.animation.PropertyValuesHolder.ofFloat(android.view.View.SCALE_Y, 0.88f, 1.08f)).apply {
            duration = 2400L; repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.REVERSE
        }
        avatar.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) { breathe.start() }
            override fun onViewDetachedFromWindow(v: android.view.View) { breathe.cancel() }
        })
        holdTargets.add(avatar)
        middle.addView(avatar, android.widget.FrameLayout.LayoutParams(dp(230), dp(230), Gravity.CENTER))
        log = TextView(this).apply { setTextColor(Color.parseColor("#E8EAED")); textSize = 16f; setLineSpacing(0f, 1.2f) }
        scroll = ScrollView(this).apply {
            addView(log); visibility = android.view.View.GONE
            setOnClickListener { tapInterrupt() }
        }
        log.setOnClickListener { tapInterrupt() }
        middle.addView(scroll, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(middle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Speaker / Mute / Captions
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        speakerBtn = callButton(row, "🔊", "Speaker") { toggleSpeaker() }
        muteBtn = callButton(row, "🎙", "Mute") {
            muted = !muted; setOn(muteBtn, muted); muteBtn.text = if (muted) "🔇" else "🎙"
        }
        captionsBtn = callButton(row, "💬", "Captions") {
            val show = scroll.visibility != android.view.View.VISIBLE
            scroll.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
            avatar.visibility = if (show) android.view.View.GONE else android.view.View.VISIBLE
            setOn(captionsBtn, show)
        }
        // Not a good moment to talk: go on in writing. Wake-up calls don't have this.
        if (mode != Scheduler.MODE_WAKE && !Prefs.currentReason(this).contains("follow-up")) callButton(row, "⌨", "Text") { toText() }
        root.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(36) })

        // Hang up
        val hang = TextView(this).apply {
            text = "📞"; textSize = 30f; gravity = Gravity.CENTER; rotation = 135f
            background = circle(Color.parseColor("#E5484D"))
        }
        if (mode == Scheduler.MODE_WAKE) {
            // Morning calls: no hang-up button. Claude ends the call once you're awake.
            root.addView(TextView(this).apply {
                text = "Athena hangs up when you're awake\nEmergency exit: hold the owl for 3 seconds"; textSize = 13f
                holdTargets.add(this)
                setTextColor(Color.parseColor("#7A818B")); gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(76)))
        } else {
            hang.setOnClickListener {
                endReason = "you hung up"
                if (!test && mode != Scheduler.MODE_CALL) Mind.slip(this, "he hung up on her call", Prefs.currentReason(this))
                hangUp(normal = false)
            }
            root.addView(hang, LinearLayout.LayoutParams(dp(76), dp(76)))
        }
        setContentView(root)
        if (mode == Scheduler.MODE_WAKE) hatch = EscapeHatch(this, { holdTargets },
            onCount = { n -> if (!ended) status.text = if (n > 0) "Keep holding… $n" else "" },
            onEscape = {
                if (!ended) {
                    endReason = "you held Athena to escape"
                    if (!test) Mind.slip(this, "he escaped the wake-up call")
                    hangUp(normal = false)
                }
            })
    }

    private val holdTargets = mutableListOf<android.view.View>()
    private var hatch: EscapeHatch? = null

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        hatch?.touch(ev)
        return super.dispatchTouchEvent(ev)
    }

    /** Speaker on/off; when off (phone at the ear) the proximity sensor turns the screen off. */
    private fun toggleSpeaker() = applySpeaker(!speakerOn)

    private fun applySpeaker(on: Boolean) {
        speakerOn = on
        AudioRoute.setSpeaker(this, on)
        setOn(speakerBtn, on)
        if (on || AudioRoute.hasHeadset(this)) releaseProximity() else acquireProximity()
    }

    private fun acquireProximity() {
        try {
            val pm = getSystemService(android.os.PowerManager::class.java)
            if (!pm.isWakeLockLevelSupported(android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
            if (proximity == null) proximity = pm.newWakeLock(android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "wakecall:ear")
            if (proximity?.isHeld != true) proximity?.acquire(MAX_CALL_MS + 60_000)
        } catch (_: Exception) { }
    }

    private fun releaseProximity() {
        try {
            if (proximity?.isHeld == true) proximity?.release(android.os.PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
        } catch (_: Exception) { }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (ended || connectedAt == 0L) return
            val sec = (System.currentTimeMillis() - connectedAt) / 1000
            timerView.text = "%02d:%02d".format(sec / 60, sec % 60)
            watchSilence()
            main.postDelayed(this, 1000)
        }
    }

    /** Every second: has he gone quiet? Wake-up: name, blunt, alarm bursts. Other calls: ask once, then hang up and try later. */
    private fun watchSilence() {
        val now = System.currentTimeMillis()
        if (!setupDone || endRequested) return
        if (player?.isPlaying() == true || toolsRunning > 0 || (muted && mode != Scheduler.MODE_WAKE)) { silence.sound(now); return }
        when (silence.tick(now)) {
            Logic.Step.NONE -> {}
            Logic.Step.ASK -> nudge(if (mode == Scheduler.MODE_WAKE) "[He has been silent for 20 seconds and may be asleep again. Say his name and ask your question again, one short line.]"
                else "[He has been quiet for a while. Ask once, in one short line, if he's still there.]")
            Logic.Step.BLUNT -> nudge("[Still silent: he is probably falling asleep. Louder and blunter, one short line: his name, the one fact that hurts most from your instructions, and \"are you up?\"]")
            Logic.Step.ALARM -> {
                status.text = if (muted) "Unmute and answer with a full sentence" else "Answer with a full sentence to stop the alarm"
                AudioRoute.maxCallVolume(this)
                CallService.burst(this)
                // Speak after the burst, then leave him room to answer.
                main.postDelayed({ if (!ended && silence.stage == 3) nudge("[The alarm just rang because he isn't answering. One loud, short line: he must sit up and answer in a full sentence.]") },
                    CallService.BURST_MS + 300)
            }
            Logic.Step.GIVE_UP -> {
                endReason = "he went silent"
                val why = Prefs.currentReason(this).ifBlank { "check-in" }
                val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
                if (!test) {
                    Mind.slip(this, "he went silent on a call", why)
                    val asleep = mode != Scheduler.MODE_CALL && Mind.asleepAgain(this, why)
                    // One retry, only for calls she made, in allowed hours, and not for surprise checks that are stale by then.
                    if (!asleep && mode != Scheduler.MODE_CALL && !why.contains("(retry)") && !why.startsWith(Watchdog.TAG) &&
                        hour in Prefs.checkStart(this) until Prefs.checkEnd(this)) {
                        Prefs.setPlannedCalls(this, Prefs.plannedCalls(this) + (now + 15 * 60_000L to
                            Report.AUTO + "(retry) " + why.removePrefix(Report.AUTO).removePrefix(Report.ASKED)))
                        Scheduler.schedulePlanned(this)
                    }
                }
                hangUp(normal = false)
            }
        }
    }

    /** A note from the app to the voice in the middle of the call; she answers it out loud. */
    private fun nudge(text: String) {
        dropModelAudio = false
        ws?.send(JSONObject().put("realtimeInput", JSONObject().put("text", text)).toString())
    }

    private var languageNudges = 0

    /** She sometimes drifts into German or another language. Unless he asked for one, the app pulls her back. */
    private fun guardLanguage() {
        if (ended || endRequested || languageNudges >= 3) return
        val last = turns.lastOrNull { it.first == "Voice" }?.second?.toString() ?: return
        if (turns.any { it.first == "Alef" && Logic.asksForLanguage(it.second.toString()) }) return
        if (!Logic.wrongLanguage(last, Prefs.lang(this))) return
        languageNudges++
        if (!test) Mind.slip(this, "wrong language", last.take(80))
        player?.flush()
        nudge("[You just spoke the wrong language. Say that again in English, in one short sentence, and stay in English.]")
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
        if (who == "Alef" && ::silence.isInitialized) {
            // On a wake-up call "mm" and "okay" don't stop the clock; a real sentence does.
            val now = System.currentTimeMillis()
            if (mode != Scheduler.MODE_WAKE || Logic.isRealReply(turns.last().second.toString())) {
                if (silence.stage == 3) status.text = ""
                silence.reply(now)
            } else silence.sound(now)
        }
        log.text = turns.joinToString("\n\n") { "${if (it.first == "Alef") "You" else "Athena"}: ${it.second.toString().trim()}" }
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun transcriptText() =
        turns.joinToString("\n") { "${it.first}: ${it.second.toString().trim()}" }

    // ---------- Gemini Live ----------

    private fun connect() {
        if (ended) return
        if (modelIdx >= models.size) { fallbackClassic("couldn't connect to Gemini Live"); return }
        val model = models[modelIdx]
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
                .put("name", "update_plan")
                .put("description", "Make a change he asks for RIGHT NOW: move/cancel/add calls (incl. 'move everything 1 hour later'), " +
                    "no calls until a time, add/finish tasks, change the plan, forget a note, and ANY app setting (wake-up time/on/off, " +
                    "tone, personality, language, voice, allowed hours, random check-ins, lights-out, watchdog). For settings: repeat the change " +
                    "back to him first and call this only after he says yes. Returns what was actually done.")
                .put("parameters", JSONObject().put("type", "OBJECT")
                    .put("properties", JSONObject().put("instruction", JSONObject().put("type", "STRING")
                        .put("description", "His request in plain words, with times."))).put("required", JSONArray().put("instruction"))))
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

        // One bad message must not end the call.
        override fun onMessage(webSocket: WebSocket, text: String) { if (mine(webSocket)) try { handle(webSocket, text) } catch (_: Exception) { } }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())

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
                else if (endRequested) { endReason = "Athena ended it"; hangUp(normal = true) }
                else if (mode == Scheduler.MODE_WAKE && reconnects < 3) {
                    reconnects++
                    try { mic?.stop() } catch (_: Exception) { }
                    try { player?.release() } catch (_: Exception) { }
                    mic = null; player = null
                    status.text = "Reconnecting…"
                    connect()
                } else {
                    endReason = "connection lost (${why.take(60)})"
                    // Dropped before a real talk happened: ring again once he's back online.
                    if (mode != Scheduler.MODE_CALL && turns.count { it.first == "Alef" } < 3)
                        Offline.hold(applicationContext, mode, Prefs.currentReason(applicationContext))
                    hangUp(normal = false)
                }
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
                    if (!dropModelAudio && !endRequested) player?.write(Base64.decode(inline.optString("data"), Base64.DEFAULT))
                }
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.let { t -> main.post { addTranscript("Alef", t) } }
            if (!endRequested) sc.optJSONObject("outputTranscription")?.optString("text")?.let { t -> main.post { addTranscript("Voice", t) } }
            if (sc.optBoolean("turnComplete")) {
                main.post { guardLanguage() }
                dropModelAudio = false
                main.post { if (!ended) status.text = "" }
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
                        val why = call.optJSONObject("args")?.optString("reason") ?: ""
                        main.post { onEndCall(w, id, name, why) }
                    }
                    "update_plan" -> {
                        val ins = call.optJSONObject("args")?.optString("instruction") ?: ""
                        main.post { status.text = "Updating your plan…" }
                        val app = applicationContext
                        val sofar = transcriptSnapshot
                        main.post { toolsRunning++ }
                        Thread {
                            val res = try { Manager.applyInstruction(app, ins, sofar, allowSettings = mode != Scheduler.MODE_WAKE) }
                                catch (_: Exception) { "Something went wrong; nothing was changed." }
                                finally { main.post { toolsRunning-- } }
                            sendToolResponse(w, id, name, JSONObject().put("result", res))
                            main.post { if (!ended) status.text = "" }
                        }.start()
                    }
                    "ask_manager" -> {
                        val q = call.optJSONObject("args")?.optString("question") ?: ""
                        main.post { status.text = "Asking Claude…" }
                        val app = applicationContext
                        val sofar = transcriptSnapshot
                        main.post { toolsRunning++ }
                        Thread {
                            val a = try { Manager.answer(app, q, sofar) } catch (_: Exception) { "I couldn't reach the manager right now." }
                                finally { main.post { toolsRunning-- } }
                            sendToolResponse(w, id, name, JSONObject().put("answer", a))
                        }.start()
                    }
                    else -> sendToolResponse(w, id, name, JSONObject().put("error", "unknown function"))
                }
            }
        }
    }

    /** The voice wants to hang up. Runs on the main thread, where the transcript is written. */
    private fun onEndCall(w: WebSocket, id: String, name: String, why: String) {
        if (ended) return
        val userTurns = turns.count { it.first == "Alef" && it.second.toString().trim().length > 3 }
        val elapsed = System.currentTimeMillis() - connectedAt
        val personal = Logic.isPersonal(Prefs.currentReason(this))
        val busy = Regex("busy|driving|class|later|he asked|he wants|مشغول|کلاس", RegexOption.IGNORE_CASE).containsMatchIn(why)
        // His last words (transcription can lag behind the tool call, so look at the last 2 turns + the voice's own reason).
        val lastHim = turns.filter { it.first == "Alef" }.takeLast(2).joinToString(" ") { it.second.toString() }
        val byeRe = Regex("bye|good ?night|hang|later|leave me|enough|go now|sleep|خداحافظ|شب ?بخیر|فعلا|بای|قطع|بسه|برو|görüşürüz|hoşça|iyi geceler|kapat", RegexOption.IGNORE_CASE)
        // When he called, only his own words count: her reason once said "he had enough rest", and she hung up on him.
        val bye = byeRe.containsMatchIn(lastHim) || (mode != Scheduler.MODE_CALL && byeRe.containsMatchIn(why))
        if (mode == Scheduler.MODE_CALL && !bye) {
            sendToolResponse(w, id, name, JSONObject().put("ok", false).put("error",
                "He called you and hasn't said goodbye. Keep talking with him; end only after he says bye or asks you to hang up."))
        } else if (mode != Scheduler.MODE_WAKE && mode != Scheduler.MODE_CALL && !personal && !busy && userTurns < 4 && elapsed < 150_000L &&
            !(Prefs.currentReason(this).contains("follow-up") && realReplies() > 0)) { // "still up?" needs one real answer, no more
            sendToolResponse(w, id, name, JSONObject().put("ok", false).put("error",
                if (Manager.isSpar(this@LiveCallActivity, mode))
                    "Too early: finish the sparring format (his heading, then the questions one at a time, then the score). " +
                    "If he hasn't started his block or clearly wants to go, call end_call again with reason 'busy'."
                else
                "Too early. You haven't covered enough: ask whether anything changed or is new today/this week, " +
                "and follow up on any vague answer. If he clearly wants to go or is busy, call end_call again with reason 'busy'."))
        } else if (mode == Scheduler.MODE_WAKE && (userTurns < 3 || realReplies() < 2 || silence.stage > 0 || elapsed < 60_000L)) {
            sendToolResponse(w, id, name, JSONObject().put("ok", false).put("error",
                "Not allowed yet: this is a wake-up call. He isn't clearly awake. Keep going until he has " +
                "answered properly and said his first task and start time."))
        } else {
            endRequested = true
            endReason = "Athena ended it" + (why.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")
            sendToolResponse(w, id, name, JSONObject().put("ok", true))
            hangUpWhenQuiet()
        }
    }

    private fun sendToolResponse(w: WebSocket, id: String, name: String, response: JSONObject) {
        val msg = JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray()
            .put(JSONObject().put("id", id).put("name", name).put("response", response))))
        w.send(msg.toString())
    }

    private fun onConnected(w: WebSocket) {
        if (ended) return
        CallService.start(this) // keeps mic + audio alive if the screen locks
        status.text = ""
        connectedAt = System.currentTimeMillis()
        if (reconnects == 0) silence.start(connectedAt) else silence.sound(connectedAt)
        main.removeCallbacks(ticker)
        main.post(ticker)
        player = LivePlayer()
        val started = LiveMic(
            onChunk = { pcm ->
                if (!ended && ws === w && !muted) {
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
                .put("parts", JSONArray().put(JSONObject().put("text",
                    if (reconnects > 0) "[The connection dropped and came back. Continue the call from where it was — don't restart. Last part:\n${transcriptSnapshot.takeLast(800)}]"
                    else "[The call just connected. Start talking now.]")))))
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
        status.text = ""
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
        CallService.stop(this)
        hatch?.cancel()
        releaseProximity()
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
        Prefs.setLastCallEnd(applicationContext)
        main.removeCallbacksAndMessages(null)
        stopAudio()
        if (mode == Scheduler.MODE_WAKE) {
            if (normal) {
                Scheduler.cancelSnooze(this)
                // People fall back asleep after "okay": check again in 15 minutes.
                if (!test) {
                    Prefs.setPlannedCalls(this, Prefs.plannedCalls(this) +
                        (System.currentTimeMillis() + 15 * 60_000L to Report.AUTO + "wake-up follow-up: still up?"))
                    Scheduler.schedulePlanned(this)
                }
            }
            else if (Scheduler.snoozeWake(this, 5, test))
                Toast.makeText(this, "Hung up early. Calling back in 5 min.", Toast.LENGTH_LONG).show()
        }
        val transcript = transcriptText() + "\n[Call ended: ${endReason.ifBlank { if (normal) "normally" else "unknown" }}]"
        val app = applicationContext
        val m = mode
        // A "how are you?" stays between them: no transcript, no review, nothing sent to Notion.
        if (m == Scheduler.MODE_PLANNED && Logic.isPersonal(Prefs.currentReason(app))) Prefs.personalNote(app)
        else if (Prefs.apiKey(app).isNotBlank()) Thread { Manager.review(app, m, transcript) }.start()
        finish()
    }

    /** Hang up and continue the same conversation in the chat. */
    private fun toText() {
        if (ended) return
        val why = Prefs.currentReason(this)
        endReason = "he switched to texting"
        val opener = if (realReplies() > 0) "Fine, in writing. Where were we?"
            else if (mode == Scheduler.MODE_CALL || why.isBlank()) "Fine, in writing. What's up?" else Logic.nudgeText(why.substringBefore(" SURPRISE").removePrefix(Watchdog.TAG))
        startActivity(Intent(this, ManagerChatActivity::class.java).putExtra("opener", opener))
        hangUp(normal = true)
    }

    /** Live didn't work: continue the same call on the classic Claude screen. */
    private fun fallbackClassic(why: String) {
        if (ended) return
        ended = true
        main.removeCallbacksAndMessages(null)
        stopAudio()
        if (mode == Scheduler.MODE_WAKE) { OfflineAlarmActivity.open(this, test); finish(); return }
        Toast.makeText(this, "Live voice unavailable ($why). Using classic call.", Toast.LENGTH_LONG).show()
        startActivity(Intent(this, CallActivity::class.java).putExtra("mode", mode).putExtra("test", test))
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (mode == Scheduler.MODE_WAKE) Toast.makeText(this, "Back doesn't work here. Hold the owl for 3 seconds.", Toast.LENGTH_SHORT).show()
        else { endReason = "you pressed back"; hangUp(normal = false) }
    }

    // Wake-up call: leaving the screen (Home / power button) doesn't end it — it nags until he's back.
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (mode == Scheduler.MODE_WAKE && !ended) CallService.nag(this)
    }

    override fun onStop() {
        super.onStop()
        if (mode == Scheduler.MODE_WAKE && !ended && !isFinishing) CallService.nag(this)
    }

    override fun onStart() {
        super.onStart()
        CallService.unnag(this)
    }

    override fun onDestroy() {
        if (!ended) { ended = true; stopAudio() }
        super.onDestroy()
    }
}
