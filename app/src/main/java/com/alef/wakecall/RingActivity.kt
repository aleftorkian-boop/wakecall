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

        /** The loud channel for calls and the offline alarm. */
        fun channel(c: Context) {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                val ch = NotificationChannel(CHANNEL, "Incoming Athena calls", NotificationManager.IMPORTANCE_HIGH)
                ch.setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
                )
                ch.enableVibration(true)
                ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                nm.createNotificationChannel(ch)
            }
        }

        /** Use Calls.ring instead: it respects the stop switch and works offline. */
        fun showIncoming(c: Context, mode: String, test: Boolean) {
            val nm = c.getSystemService(NotificationManager::class.java)
            channel(c)
            val open = Intent(c, RingActivity::class.java)
                .putExtra("mode", mode)
                .putExtra("test", test)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pi = PendingIntent.getActivity(
                c, 100, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = if (mode == Scheduler.MODE_WAKE) "Athena: wake-up call" else "Athena is calling"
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

        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
        fun circle(color: Int) = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(color)
        }
        window.statusBarColor = Color.parseColor("#241D55")
        window.navigationBarColor = Color.parseColor("#0B0D11")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#241D55"), Color.parseColor("#13122E"), Color.parseColor("#0C0D16")))
            setPadding(dp(24), dp(72), dp(24), dp(56))
        }
        root.addView(TextView(this).apply {
            text = "Athena"; setTextColor(Color.WHITE); textSize = 38f; gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = when {
                mode == Scheduler.MODE_WAKE -> "Wake-up call"
                mode == Scheduler.MODE_PLANNED && Prefs.currentReason(this@RingActivity).startsWith(Watchdog.TAG) ->
                    "I noticed something…"
                mode == Scheduler.MODE_PLANNED && Prefs.currentReason(this@RingActivity).isNotBlank() ->
                    Prefs.currentReason(this@RingActivity)
                else -> "Incoming call"
            }
            setTextColor(Color.parseColor("#AAB0B8")); textSize = 16f; gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), 0)
        })
        val middle = android.widget.FrameLayout(this)
        middle.addView(android.widget.ImageView(this).apply {
            setImageResource(R.drawable.athena_owl)
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            background = circle(Color.parseColor("#1F2035"))
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }, android.widget.FrameLayout.LayoutParams(dp(168), dp(168), Gravity.CENTER))
        root.addView(middle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun action(icon: String, label: String, color: String, rot: Float, onClick: () -> Unit) {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            col.addView(TextView(this).apply {
                text = icon; textSize = 30f; gravity = Gravity.CENTER; rotation = rot
                background = circle(Color.parseColor(color))
                setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(dp(76), dp(76)))
            col.addView(TextView(this).apply {
                text = label; textSize = 14f; setTextColor(Color.parseColor("#C9CDD3")); gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, 0)
            })
            row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        action("📞", if (mode == Scheduler.MODE_WAKE && !test) "Snooze" else "Decline", "#E5484D", 135f) { decline() }
        // Not a good moment to talk? Same thing in writing. Wake-up calls don't have this.
        if (mode != Scheduler.MODE_WAKE) action("⌨", "Text", "#3F338F", 0f) { toText() }
        action("📞", "Answer", "#2E9D5B", 0f) { answer() }
        root.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        setContentView(root)

        startRinging()
        // Claude writes the call brief while it rings, so it's ready when you answer.
        if (Prefs.apiKey(this).isNotBlank() && Prefs.geminiKey(this).isNotBlank()) Manager.prefetch(this, mode)
        // Give up after 75 s: a missed wake-up call comes back in 3 minutes.
        handler.postDelayed({ if (!handled) decline(timedOut = true) }, 75_000)
    }

    private fun startRinging() {
        // A previous call can leave the phone in "call mode" (earpiece, call volume) — reset it so this rings out loud.
        AudioRoute.leaveCall(this)
        try {
            val am = getSystemService(android.media.AudioManager::class.java)
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_ALARM)
            val want = if (mode == Scheduler.MODE_WAKE) max else (max * 0.8).toInt()
            if (am.getStreamVolume(android.media.AudioManager.STREAM_ALARM) < want)
                am.setStreamVolume(android.media.AudioManager.STREAM_ALARM, want, 0)
        } catch (_: Exception) { }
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

    private fun toText() {
        if (handled) return
        handled = true
        stopRinging()
        val why = Prefs.currentReason(this)
        val opener = if (why.isBlank()) "Fine, in writing. What are you on right now?"
            else Logic.nudgeText(why.removePrefix(Watchdog.TAG).substringBefore(" SURPRISE"))
        // "Still up?" answered in writing counts: he is awake enough to type.
        startActivity(Intent(this, if (why.startsWith("Evening review: ")) ReviewActivity::class.java else ManagerChatActivity::class.java)
            .putExtra("opener", opener).putExtra("quiet", true))
        finish()
    }

    private fun decline(timedOut: Boolean = false) {
        if (handled) return
        handled = true
        stopRinging()
        if (!test) Mind.slip(this, if (mode == Scheduler.MODE_WAKE) "wake-up not answered" else "call not answered", Prefs.currentReason(this))
        if (mode == Scheduler.MODE_WAKE) Scheduler.snoozeWake(this, 3, test)
        // "Still up?" rang out: he is asleep again.
        else if (timedOut && !test) Mind.asleepAgain(this, Prefs.currentReason(this))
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
