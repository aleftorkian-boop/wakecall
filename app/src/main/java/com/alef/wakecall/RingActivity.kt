package com.alef.wakecall

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class RingActivity : Activity() {

    companion object {
        const val CHANNEL = "incoming_calls_v1"
        const val NOTIF_ID = 42

        fun showIncoming(c: Context, mode: String, test: Boolean) {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                val ch = NotificationChannel(CHANNEL, "Incoming Claude calls", NotificationManager.IMPORTANCE_HIGH)
                ch.setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
                )
                ch.enableVibration(true)
                ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                nm.createNotificationChannel(ch)
            }
            val open = Intent(c, RingActivity::class.java)
                .putExtra("mode", mode)
                .putExtra("test", test)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pi = PendingIntent.getActivity(
                c, 100, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = if (mode == Scheduler.MODE_WAKE) "Claude: wake-up call" else "Claude is calling"
            val n = Notification.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.sym_call_incoming)
                .setContentTitle(title)
                .setContentText("Tap to answer")
                .setCategory(Notification.CATEGORY_CALL)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setOngoing(true)
                .setAutoCancel(true)
                .build()
            n.flags = n.flags or Notification.FLAG_INSISTENT
            nm.notify(NOTIF_ID, n)
        }
    }

    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var mode: String
    private var test = false
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mode = intent.getStringExtra("mode") ?: Scheduler.MODE_CHECK
        test = intent.getBooleanExtra("test", false)
        getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#101418"))
            setPadding(48, 48, 48, 48)
        }
        root.addView(TextView(this).apply {
            text = if (mode == Scheduler.MODE_WAKE) "Wake-up call" else "Incoming call"
            setTextColor(Color.LTGRAY); textSize = 18f; gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Claude"
            setTextColor(Color.WHITE); textSize = 42f; gravity = Gravity.CENTER
            setPadding(0, 16, 0, 120)
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val decline = Button(this).apply {
            text = if (mode == Scheduler.MODE_WAKE && !test) "Snooze 3 min" else "Decline"
            setBackgroundColor(Color.parseColor("#C62828")); setTextColor(Color.WHITE); textSize = 18f
            setOnClickListener { decline() }
        }
        val answer = Button(this).apply {
            text = "Answer"
            setBackgroundColor(Color.parseColor("#2E7D32")); setTextColor(Color.WHITE); textSize = 18f
            setOnClickListener { answer() }
        }
        val lp = LinearLayout.LayoutParams(0, 180, 1f).apply { setMargins(24, 0, 24, 0) }
        row.addView(decline, lp)
        row.addView(answer, LinearLayout.LayoutParams(0, 180, 1f).apply { setMargins(24, 0, 24, 0) })
        root.addView(row)
        setContentView(root)

        startRinging()
        // Claude writes the call brief while it rings, so it's ready when you answer.
        if (Prefs.apiKey(this).isNotBlank() && Prefs.geminiKey(this).isNotBlank()) Manager.prefetch(this, mode)
        // Give up after 75 s: a missed wake-up call comes back in 3 minutes.
        handler.postDelayed({ if (!handled) decline() }, 75_000)
    }

    private fun startRinging() {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@RingActivity, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (_: Exception) { }
        try {
            vibrator = getSystemService(Vibrator::class.java)
            vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 900, 700), 0))
        } catch (_: Exception) { }
    }

    private fun stopRinging() {
        try { player?.stop(); player?.release() } catch (_: Exception) { }
        player = null
        try { vibrator?.cancel() } catch (_: Exception) { }
    }

    private fun answer() {
        if (handled) return
        handled = true
        stopRinging()
        val screen = if (Prefs.geminiKey(this).isNotBlank()) LiveCallActivity::class.java else CallActivity::class.java
        startActivity(Intent(this, screen).putExtra("mode", mode).putExtra("test", test))
        finish()
    }

    private fun decline() {
        if (handled) return
        handled = true
        stopRinging()
        if (mode == Scheduler.MODE_WAKE) Scheduler.snoozeWake(this, 3, test)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { /* must answer or decline */ }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopRinging()
        super.onDestroy()
    }
}
