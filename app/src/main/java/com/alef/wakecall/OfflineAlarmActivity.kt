package com.alef.wakecall

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * The wake-up that needs no internet: loud alarm, and in between Athena's recorded lines (or the phone's own voice).
 * It ends only when he holds the owl for 3 seconds. followUp = the short "still up?" check afterwards: one tap, or the alarm starts again.
 */
class OfflineAlarmActivity : Activity() {

    companion object {
        private const val TONE_MS = 7_000L
        private const val MAX_MS = 10 * 60_000L

        private fun intent(c: Context, followUp: Boolean, test: Boolean) = Intent(c, OfflineAlarmActivity::class.java)
            .putExtra("followUp", followUp).putExtra("test", test)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

        /** From a call screen that is already open. */
        fun open(a: Activity, test: Boolean) = a.startActivity(intent(a, false, test))

        /** From an alarm: full screen, also over the lock screen. */
        fun show(c: Context, followUp: Boolean, test: Boolean) {
            RingActivity.channel(c)
            val pi = PendingIntent.getActivity(c, 101, intent(c, followUp, test), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(c, RingActivity.CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(if (followUp) "Still up?" else "Wake up, Alef")
                .setContentText("No internet, so this is the alarm. Tap to open it.")
                .setCategory(Notification.CATEGORY_ALARM)
                .setFullScreenIntent(pi, true).setContentIntent(pi)
                .setOngoing(true).setAutoCancel(true).build()
            n.flags = n.flags or Notification.FLAG_INSISTENT
            c.getSystemService(NotificationManager::class.java).notify(RingActivity.NOTIF_ID, n)
        }
    }

    private val h = Handler(Looper.getMainLooper())
    private var tone: MediaPlayer? = null
    private var voice: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var lines: List<WakeLines.Line> = emptyList()
    private var next = 0
    private var done = false
    private var full = true // the real alarm; false while the short check waits for a tap
    private var test = false
    private lateinit var status: TextView
    private lateinit var caption: TextView
    private lateinit var owl: OwlView
    private lateinit var root: LinearLayout
    private var hatch: EscapeHatch? = null
    private val am by lazy { getSystemService(AudioManager::class.java) }
    private val alarmAudio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true); setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        getSystemService(NotificationManager::class.java).cancel(RingActivity.NOTIF_ID)
        test = intent.getBooleanExtra("test", false)
        full = !intent.getBooleanExtra("followUp", false)
        volumeControlStream = AudioManager.STREAM_ALARM
        AudioRoute.leaveCall(this)
        lines = WakeLines.forNow(this)
        buildUi()
        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                try { tts?.language = Locale.US } catch (_: Exception) { }
                tts?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { h.post { afterVoice() } }
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) { h.post { afterVoice() } }
                })
                ttsReady = true
            }
        }
        if (full) startAlarm() else softCheck()
    }

    // ---------- screen ----------

    private fun buildUi() {
        window.statusBarColor = Color.parseColor("#241D55"); window.navigationBarColor = Ui.BG
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = Ui.night(); setPadding(Ui.dp(context, 24), Ui.dp(context, 56), Ui.dp(context, 24), Ui.dp(context, 40))
        }
        root.addView(Ui.text(this, java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date()), 56f, Color.WHITE, true).apply { gravity = Gravity.CENTER })
        root.addView(Ui.text(this, if (full) "Wake-up, no internet" else "Still up?", 16f, Ui.LILAC).apply { gravity = Gravity.CENTER })
        owl = OwlView(this)
        root.addView(FrameLayout(this).apply { addView(owl, FrameLayout.LayoutParams(Ui.dp(context, 250), Ui.dp(context, 224), Gravity.CENTER)) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        caption = Ui.text(this, "", 21f, Ui.FG).apply { gravity = Gravity.CENTER; minLines = 3 }
        root.addView(caption)
        status = Ui.text(this, if (full) "Hold the owl for 3 seconds once you're standing" else "", 15f, Ui.GOLD).apply {
            gravity = Gravity.CENTER; setPadding(0, Ui.dp(context, 20), 0, 0)
        }
        root.addView(status)
        setContentView(root)
        hatch = EscapeHatch(this, { if (full) listOf<View>(owl) else emptyList() },
            onCount = { n -> if (!done) status.text = if (n > 0) "Keep holding… $n" else "Hold the owl for 3 seconds once you're standing" },
            onEscape = { awake() })
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean { hatch?.touch(ev); return super.dispatchTouchEvent(ev) }

    // ---------- the alarm ----------

    private fun startAlarm() {
        full = true
        status.text = "Hold the owl for 3 seconds once you're standing"
        buzz(longArrayOf(0, 900, 600), 0)
        startTone()
        h.postDelayed({ speak() }, 3_000)
        h.postDelayed({ if (!done) giveUp() }, MAX_MS)
    }

    private fun maxVolume() = try { am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) } catch (_: Exception) { }

    private fun startTone() {
        if (done || !full) return
        maxVolume()
        try {
            if (tone == null) tone = MediaPlayer().apply {
                setAudioAttributes(alarmAudio)
                setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
                setDataSource(this@OfflineAlarmActivity, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                isLooping = true; prepare()
            }
            tone?.start()
        } catch (_: Exception) { tone = null }
    }

    /** Alarm pauses, one line, alarm again. */
    private fun speak() {
        if (done || lines.isEmpty()) return
        val l = lines[next % lines.size]; next++
        caption.text = l.text
        try { tone?.pause() } catch (_: Exception) { }
        maxVolume()
        owl.mood = OwlView.Mood.SPEAKING
        val f = l.file
        if (f != null) try {
            voice?.release()
            voice = MediaPlayer().apply {
                setAudioAttributes(alarmAudio); setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
                setDataSource(f.path)
                setOnCompletionListener { h.post { afterVoice() } }
                setOnErrorListener { _, _, _ -> h.post { afterVoice() }; true }
                prepare(); start()
            }
            return
        } catch (_: Exception) { }
        if (ttsReady && tts?.speak(l.text, TextToSpeech.QUEUE_FLUSH, null, "w$next") == TextToSpeech.SUCCESS) return
        h.postDelayed({ afterVoice() }, 500)
    }

    private fun afterVoice() {
        if (done) return
        owl.mood = OwlView.Mood.LISTENING
        if (!full) return
        startTone()
        h.removeCallbacks(again); h.postDelayed(again, TONE_MS)
    }

    private val again = Runnable { speak() }

    // ---------- the short check ----------

    private fun softCheck() {
        lines = listOf(WakeLines.Line("Still up, Alef? Tap the button.", null))
        caption.text = lines[0].text
        buzz(longArrayOf(0, 400, 300, 400), -1)
        val b = Ui.pill(this, "I'm up", Ui.GOLD, Ui.BG) { finishQuiet() }
        root.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 64)).apply { topMargin = Ui.dp(this@OfflineAlarmActivity, 20) })
        h.postDelayed({ speak() }, 1_200)
        h.postDelayed({ if (!done) speak() }, 25_000)
        h.postDelayed({ if (!done) { if (!test) Mind.slip(this, "fell asleep after the wake-up call"); root.removeView(b); lines = WakeLines.forNow(this); startAlarm() } }, 60_000)
    }

    // ---------- ending ----------

    private fun buzz(p: LongArray, repeat: Int) = try { getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createWaveform(p, repeat)) } catch (_: Exception) { }

    private fun silence() {
        done = true
        h.removeCallbacksAndMessages(null)
        hatch?.cancel()
        try { tone?.release() } catch (_: Exception) { }
        try { voice?.release() } catch (_: Exception) { }
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) { }
        tone = null; voice = null; tts = null
        try { getSystemService(Vibrator::class.java).cancel() } catch (_: Exception) { }
        try { getSystemService(NotificationManager::class.java).cancel(RingActivity.NOTIF_ID) } catch (_: Exception) { }
    }

    private fun awake() {
        if (done) return
        silence()
        if (!test) {
            Scheduler.cancelSnooze(this); Offline.clear(this)
            Prefs.setLastCallEnd(this)
            Prefs.addNote(this, java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(java.util.Date()) + ": Wake-up by the offline alarm; he stopped it.")
            Prefs.setPlannedCalls(this, Prefs.plannedCalls(this) + (System.currentTimeMillis() + 10 * 60_000L to Report.AUTO + "wake-up follow-up: still up?"))
            Scheduler.schedulePlanned(this)
        }
        owl.mood = OwlView.Mood.LISTENING
        caption.text = "Up. " + Answers.now(this)
        status.text = "I'll check once more in 10 minutes"
        h.postDelayed({ finish() }, 15_000)
        root.setOnClickListener { finish() }
    }

    private fun finishQuiet() { if (!done) { silence(); if (!test) Scheduler.cancelSnooze(this); finish() } }

    /** Ten minutes without an answer: stop for a while, then again (up to three times). */
    private fun giveUp() {
        silence()
        if (!test) { Mind.slip(this, "wake-up not answered", "offline alarm"); Scheduler.snoozeWake(this, 5, false) }
        finish()
    }

    // Leaving the screen doesn't stop it: the sound goes on and the alarm comes back to the front.
    override fun onStop() {
        super.onStop()
        if (!done && !isFinishing) h.postDelayed({ if (!done) show(this, !full, test) }, 4_000)
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        getSystemService(NotificationManager::class.java).cancel(RingActivity.NOTIF_ID)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (done) finish() }

    override fun onDestroy() { if (!done) silence(); h.removeCallbacksAndMessages(null); super.onDestroy() }
}
