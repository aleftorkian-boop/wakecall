package com.alef.wakecall

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Keeps a live call running like a real phone call (mic + audio continue when the screen locks),
 * and during wake-up calls "nags" — loud alarm + call screen pops back — if he leaves the call screen.
 */
class CallService : Service() {
    companion object {
        private const val ACTION_START = "start"
        private const val ACTION_NAG = "nag"
        private const val ACTION_UNNAG = "unnag"
        private const val ACTION_BURST = "burst"
        private const val FG_ID = 43
        private const val NAG_ID = 44
        private const val CH = "active_call_v1"
        const val BURST_MS = 5_000L
        @Volatile var running = false

        fun start(c: Context) = send(c, ACTION_START, true)
        fun nag(c: Context) { if (running) send(c, ACTION_NAG, false) }
        fun unnag(c: Context) { if (running) send(c, ACTION_UNNAG, false) }
        /** A few seconds of alarm, then quiet again so he can be heard. */
        fun burst(c: Context) { if (running) send(c, ACTION_BURST, false) }
        fun stop(c: Context) { try { c.stopService(Intent(c, CallService::class.java)) } catch (_: Exception) { } }

        private fun send(c: Context, action: String, foreground: Boolean) {
            try {
                val i = Intent(c, CallService::class.java).setAction(action)
                if (foreground) c.startForegroundService(i) else c.startService(i)
            } catch (_: Exception) { }
        }
    }

    private val h = Handler(Looper.getMainLooper())
    private var alarm: MediaPlayer? = null
    private var nagging = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> goForeground()
            ACTION_NAG -> startNag()
            ACTION_UNNAG -> stopNag()
            ACTION_BURST -> burstAlarm()
        }
        return START_NOT_STICKY
    }

    private fun openCall(): PendingIntent = PendingIntent.getActivity(this, 200,
        Intent(this, LiveCallActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null)
            nm.createNotificationChannel(NotificationChannel(CH, "Call in progress", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("Call with Athena in progress")
            .setContentText("Tap to return to the call")
            .setOngoing(true)
            .setContentIntent(openCall())
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(FG_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(FG_ID, n)
            running = true
        } catch (_: Exception) { stopSelf() }
    }

    private val loop = object : Runnable {
        override fun run() {
            if (!nagging) return
            popCallScreen()
            h.postDelayed(this, 15_000)
        }
    }

    private fun burstAlarm() {
        if (nagging || alarm != null) return
        playAlarm()
        h.postDelayed({ if (!nagging) silence() }, BURST_MS)
    }

    private fun silence() {
        try { alarm?.stop(); alarm?.release() } catch (_: Exception) { }
        alarm = null
    }

    private fun startNag() {
        if (nagging) return
        nagging = true
        silence() // a burst may be playing
        playAlarm()
        h.postDelayed(loop, 2_000)
    }

    private fun playAlarm() {
        try {
            val am = getSystemService(AudioManager::class.java)
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            alarm = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                setDataSource(this@CallService, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                isLooping = true; prepare(); start()
            }
        } catch (_: Exception) { }
    }

    /** Full-screen "come back" alert — shows over the lock screen and turns the screen on. */
    private fun popCallScreen() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(RingActivity.CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(RingActivity.CHANNEL, "Incoming Athena calls",
                NotificationManager.IMPORTANCE_HIGH))
        val n = Notification.Builder(this, RingActivity.CHANNEL)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("You left your wake-up call")
            .setContentText("Tap to go back — it won't stop until you do")
            .setCategory(Notification.CATEGORY_ALARM)
            .setFullScreenIntent(openCall(), true)
            .setContentIntent(openCall())
            .setAutoCancel(true)
            .build()
        nm.cancel(NAG_ID)
        nm.notify(NAG_ID, n)
    }

    private fun stopNag() {
        nagging = false
        h.removeCallbacksAndMessages(null)
        silence()
        try { getSystemService(NotificationManager::class.java).cancel(NAG_ID) } catch (_: Exception) { }
    }

    override fun onDestroy() {
        stopNag()
        running = false
        super.onDestroy()
    }
}
