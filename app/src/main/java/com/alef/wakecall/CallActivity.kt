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
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class CallActivity : Activity(), TextToSpeech.OnInitListener {

    companion object {
        const val GOOGLE_PKG = "com.google.android.googlequicksearchbox"
        const val GOOGLE_SERVICE = "com.google.android.voicesearch.serviceapi.GoogleRecognitionService"
    }

    private lateinit var mode: String
    private var test = false
    private lateinit var tts: TextToSpeech
    private var recognizer: SpeechRecognizer? = null
    private val msgs = mutableListOf<Pair<String, String>>()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var scroll: ScrollView

    private var stream = AudioManager.STREAM_VOICE_CALL
    private var audioRestored = false

    /** Play Claude like a real phone call (speaker or headset) so the phone's echo canceller can remove it from the mic. */
    private fun enterCallAudio() {
        try {
            val am = getSystemService(AudioManager::class.java)
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                val devices = am.availableCommunicationDevices
                val headset = devices.firstOrNull {
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                val speaker = devices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                (headset ?: speaker)?.let { am.setCommunicationDevice(it) }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
        } catch (_: Exception) { }
    }

    private fun restoreAudio() {
        if (audioRestored) return
        audioRestored = true
        leaveCallAudio()
    }

    /** Normal mic mode while Alef talks: call processing lowers speech-recognition accuracy. */
    private fun leaveCallAudio() {
        try {
            val am = getSystemService(AudioManager::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) { }
    }
    private var silences = 0
    private var listening = false
    private var ended = false
    private var started = false
    private var speaking = false
    private var seq = 0
    private var wasInterrupted = false
    private lateinit var meter: TextView
    private var cloud = false
    private val voice = VoiceInput(object : VoiceInput.Callback {
        override fun onLevel(level: Int) { main.post { showLevel(level) } }
        override fun onBargeIn() { main.post { cloudBargeIn() } }
        override fun onSpeechStart() { main.post { if (listening && !ended) status.text = "🎙 Hearing you…" } }
        override fun onUtterance(pcm: ShortArray?) { main.post { onCloudUtterance(pcm) } }
    })
    private val bargeIn = BargeIn(
        onLevel = { lvl -> main.post { showLevel(lvl) } },
        onVoice = { main.post { interrupt() } }
    )

    private fun showLevel(lvl: Int) {
        if (!speaking && !listening) return
        val bars = (lvl / 150).coerceIn(0, 20)
        meter.text = "mic  " + "▮".repeat(bars) + "▯".repeat(20 - bars) + "  $lvl"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mode = intent.getStringExtra("mode") ?: Scheduler.MODE_CALL
        test = intent.getBooleanExtra("test", false)
        stream = AudioManager.STREAM_VOICE_CALL
        enterCallAudio()
        volumeControlStream = stream

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#101418"))
            setPadding(40, 60, 40, 40)
        }
        root.addView(TextView(this).apply {
            text = "Athena"; setTextColor(Color.WHITE); textSize = 34f; gravity = Gravity.CENTER
            holdTargets.add(this)
        })
        status = TextView(this).apply {
            text = "Connecting…"; setTextColor(Color.parseColor("#80CBC4")); textSize = 16f
            gravity = Gravity.CENTER; setPadding(0, 8, 0, 24)
        }
        holdTargets.add(status)
        root.addView(status)
        meter = TextView(this).apply {
            setTextColor(Color.parseColor("#5F6368")); textSize = 12f; gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.MONOSPACE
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
            hang.setOnLongClickListener { hangUp(byClaude = false); true }
        } else {
            hang.setOnClickListener { hangUp(byClaude = false) }
        }
        if (mode == Scheduler.MODE_WAKE) hang.visibility = android.view.View.GONE
        root.addView(hang, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 170).apply { topMargin = 24 })
        setContentView(root)
        if (mode == Scheduler.MODE_WAKE) hatch = EscapeHatch(this, { holdTargets },
            onCount = { n -> if (!ended) status.text = if (n > 0) "Keep holding… $n" else "" },
            onEscape = { hangUp(byClaude = false) })
        val tap = android.view.View.OnClickListener { if (speaking) interrupt() }
        root.setOnClickListener(tap)
        scroll.setOnClickListener(tap)
        log.setOnClickListener(tap)

        if (mode == Scheduler.MODE_WAKE) {
            try {
                val am = getSystemService(AudioManager::class.java)
                am.setStreamVolume(stream, am.getStreamMaxVolume(stream), 0)
            } catch (_: Exception) { }
        }
        cloud = Prefs.geminiKey(this).isNotBlank() &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (cloud) voice.start()
        tts = TextToSpeech(this, this)
    }

    private val holdTargets = mutableListOf<android.view.View>()
    private var hatch: EscapeHatch? = null

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        hatch?.touch(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onInit(result: Int) {
        if (result != TextToSpeech.SUCCESS) {
            status.text = "Text-to-speech isn't available on this phone."
            return
        }
        try { tts.language = Locale.forLanguageTag(Prefs.lang(this)) } catch (_: Exception) { }
        Voices.apply(this, tts)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { main.post { onSpeechStarted(utteranceId) } }
            override fun onDone(utteranceId: String?) { main.post { afterSpeak(utteranceId) } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post { afterSpeak(utteranceId) } }
        })
        if (!started) {
            started = true
            msgs.add("user" to "[call connected]")
            askClaude()
        }
    }

    private fun append(line: String) {
        log.append(line + "\n\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun askClaude() {
        if (ended) return
        status.text = "Athena is thinking…"
        val system = Claude.systemPrompt(this, mode)
        val snapshot = msgs.toList()
        val app = applicationContext
        Thread {
            val reply = Claude.chat(app, system, snapshot, 300)
            main.post { onReply(reply) }
        }.start()
    }

    private fun onReply(reply: String) {
        if (ended) return
        if (reply.startsWith("[ERROR]")) {
            // Nothing works by voice: a wake-up becomes the offline alarm, everything else goes on in writing.
            if (msgs.count { it.first == "assistant" } == 0) {
                ended = true
                try { voice.stop() } catch (_: Exception) { }
                restoreAudio()
                if (mode == Scheduler.MODE_WAKE) OfflineAlarmActivity.open(this, test)
                else startActivity(android.content.Intent(this, ManagerChatActivity::class.java).putExtra("opener",
                    if (mode == Scheduler.MODE_CALL) "No connection for a voice call. Write to me: I can still read your schedule." else Logic.nudgeText(Prefs.currentReason(this))))
                finish(); return
            }
            append(reply)
            speak("I can't reach Claude right now. Check your internet or API key.", "end")
            return
        }
        val endsCall = reply.contains("[END]")
        val text = reply.replace("[END]", "").trim()
        msgs.add("assistant" to (text.ifBlank { "…" }))
        append("Claude: $text")
        status.text = "Athena is talking…"
        speak(text.ifBlank { "Okay." }, if (endsCall) "end" else "turn")
    }

    private val player = PcmPlayer()

    private fun speak(text: String, kind: String) {
        seq++
        speaking = true
        val id = "$kind-$seq"
        if (Prefs.geminiVoiceOn(this) && Prefs.geminiKey(this).isNotBlank()) {
            val mySeq = seq
            val app = applicationContext
            val style = GeminiTts.style(mode)
            Thread {
                val audio = GeminiTts.synthesize(app, text, style)
                main.post {
                    if (ended || seq != mySeq || !speaking) return@post
                    if (audio == null) phoneSpeak(text, id)
                    else player.play(audio,
                        onStart = { main.post { onSpeechStarted(id) } },
                        onDone = { main.post { afterSpeak(id) } })
                }
            }.start()
        } else {
            phoneSpeak(text, id)
        }
    }

    private fun phoneSpeak(text: String, id: String) {
        val params = Bundle().apply { putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, stream) }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, id)
    }

    private fun isCurrent(id: String?) = id != null && id.substringAfter("-") == seq.toString()

    private fun onSpeechStarted(id: String?) {
        if (ended || !isCurrent(id) || !speaking) return
        if (id!!.startsWith("turn")) {
            status.text = "Athena is talking… (tap or talk to interrupt)"
            if (cloud) {
                voice.setMode(if (Prefs.voiceInterrupt(this)) VoiceInput.Mode.SPEAKING else VoiceInput.Mode.SPEAKING_NO_BARGE)
            } else if (Prefs.voiceInterrupt(this) &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                val mySeq = seq
                main.postDelayed({ if (speaking && seq == mySeq && !ended) bargeIn.start() }, 600)
            }
        }
    }

    private fun afterSpeak(id: String?) {
        if (ended || !isCurrent(id) || !speaking) return
        speaking = false
        bargeIn.stop()
        if (cloud) voice.setMode(VoiceInput.Mode.OFF)
        meter.text = ""
        if (id!!.startsWith("end")) hangUp(byClaude = true) else listen()
    }

    /** Alef cut in: stop talking immediately and listen. */
    private fun interrupt() {
        if (ended || !speaking) return
        speaking = false
        seq++ // invalidate the running utterance's callbacks
        bargeIn.stop()
        tts.stop()
        player.stop()
        meter.text = ""
        wasInterrupted = true
        append("— (interrupted)")
        listen()
    }

    /** Voice barge-in with the app's own recorder: it is already recording you (incl. your first words). */
    private fun cloudBargeIn() {
        if (ended || !speaking) return
        speaking = false
        seq++
        tts.stop()
        player.stop()
        wasInterrupted = true
        append("— (interrupted)")
        listening = true
        status.text = "🎙 Hearing you…"
    }

    private fun onCloudUtterance(pcm: ShortArray?) {
        if (ended || !listening) return
        meter.text = ""
        if (pcm == null) { heard(null); return }
        status.text = "Transcribing…"
        val app = applicationContext
        Thread {
            val r = Gemini.transcribe(app, pcm)
            main.post {
                if (r.error != null) append("[transcription failed: ${r.error}]")
                heard(r.text)
            }
        }.start()
    }

    private fun listen() {
        if (ended) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            append("[Microphone permission missing — open WakeCall and tap 'Grant permissions']")
            speak("I can't hear you. Give me microphone permission in the app.", "end")
            return
        }
        if (cloud) {
            listening = true
            status.text = "Listening…"
            voice.setMode(VoiceInput.Mode.LISTENING)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            append("[No speech recognition on this phone — install or enable the Google app]")
            speak("Speech recognition isn't available on this phone.", "end")
            return
        }
        val r = recognizer ?: createRecognizer().also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        val lang = Prefs.lang(this@CallActivity)
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        }
        listening = true
        status.text = "Listening…"
        r.startListening(i)
    }

    private var usingGoogle = false

    /** Google's recognizer is much more accurate than Samsung's default on Galaxy phones. */
    private fun createRecognizer(): SpeechRecognizer {
        if (false) {
            try {
                packageManager.getPackageInfo(GOOGLE_PKG, 0)
                usingGoogle = true
                return SpeechRecognizer.createSpeechRecognizer(this,
                    android.content.ComponentName(GOOGLE_PKG, GOOGLE_SERVICE))
            } catch (_: Exception) { }
        }
        usingGoogle = false
        return SpeechRecognizer.createSpeechRecognizer(this)
    }
    private var usingGoogleFailed = false

    private fun biasWords(): ArrayList<String> {
        val words = Regex("[\\p{Lu}0-9][\\p{L}0-9'-]{2,}")
            .findAll(Prefs.context(this)).map { it.value }.toMutableList()
        words.addAll(listOf("Claude", "Alef"))
        return ArrayList(words.distinct().take(50))
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { status.text = "…" }
        override fun onError(error: Int) {
            // If Google's recognizer can't be used here, fall back to the phone's default once.
            if (usingGoogle && !usingGoogleFailed && listening &&
                (error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                 error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                 error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)) {
                usingGoogleFailed = true
                listening = false
                try { recognizer?.destroy() } catch (_: Exception) { }
                recognizer = null
                main.post { listen() }
                return
            }
            if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                append("[speech recognition error $error]")
            }
            heard(null)
        }
        override fun onResults(results: Bundle?) {
            heard(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
        }
        override fun onPartialResults(partialResults: Bundle?) {
            val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!t.isNullOrBlank() && listening) status.text = "“$t”"
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun heard(text: String?) {
        if (ended || !listening) return
        listening = false
        if (text.isNullOrBlank()) {
            silences++
            if (mode != Scheduler.MODE_WAKE && silences >= 3) { hangUp(byClaude = false); return }
            // Fully asleep: stop burning API calls, ring again in 5 min instead.
            if (mode == Scheduler.MODE_WAKE && silences >= 12) { hangUp(byClaude = false); return }
            msgs.add("user" to (if (wasInterrupted) "[he interrupted you but then said nothing] " else "") +
                "[silence — Alef said nothing; $silences in a row]")
        } else {
            silences = 0
            append("You: $text")
            msgs.add("user" to if (wasInterrupted) "[he interrupted you mid-sentence] $text" else text)
        }
        wasInterrupted = false
        askClaude()
    }

    private fun hangUp(byClaude: Boolean) {
        if (ended) return
        ended = true
        Prefs.setLastCallEnd(applicationContext)
        listening = false
        speaking = false
        bargeIn.stop()
        voice.stop()
        player.stop()
        try { recognizer?.destroy() } catch (_: Exception) { }
        try { tts.stop(); tts.shutdown() } catch (_: Exception) { }
        restoreAudio()
        if (mode == Scheduler.MODE_WAKE) {
            if (byClaude) Scheduler.cancelSnooze(this)
            else if (Scheduler.snoozeWake(this, 5, test))
                Toast.makeText(this, "Hung up early. Athena calls back in 5 min.", Toast.LENGTH_LONG).show()
        }
        saveNote()
        finish()
    }

    private fun saveNote() {
        val spoken = msgs.filter { !it.second.startsWith("[") }
        if (spoken.size < 2) return
        val transcript = spoken.joinToString("\n") { (if (it.first == "user") "Alef" else "Claude") + ": " + it.second }
        val app = applicationContext
        val m = mode
        Thread { Manager.review(app, m, transcript) }.start()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (mode == Scheduler.MODE_WAKE) {
            Toast.makeText(this, "Back doesn't work here. Hold \"Athena\" for 3 seconds.", Toast.LENGTH_SHORT).show()
        } else {
            hangUp(byClaude = false)
        }
    }

    override fun onDestroy() {
        restoreAudio()
        if (!ended) {
            ended = true
            bargeIn.stop()
            voice.stop()
            player.stop()
            try { recognizer?.destroy() } catch (_: Exception) { }
            try { tts.stop(); tts.shutdown() } catch (_: Exception) { }
        }
        super.onDestroy()
    }
}
