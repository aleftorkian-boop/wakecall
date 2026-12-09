package com.alef.wakecall

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Calls that couldn't happen because there was no internet ring as soon as the phone is back online. */
object Offline {
    private const val JOB = 77
    private const val KEY = "offlineCall"
    private const val MAX_AGE = 6 * 3600_000L

    fun online(c: Context): Boolean = try {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (_: Exception) { true }

    private fun sp(c: Context) = c.getSharedPreferences("wakecall", Context.MODE_PRIVATE)

    /** Keep one waiting call; a wake-up call always wins over a check-in. */
    fun hold(c: Context, mode: String, reason: String) {
        val old = held(c)
        if (old != null && old.optString("mode") == Scheduler.MODE_WAKE && mode != Scheduler.MODE_WAKE &&
            System.currentTimeMillis() - old.optLong("at") < MAX_AGE) return
        val o = JSONObject().put("mode", mode).put("reason", reason).put("at", System.currentTimeMillis())
        sp(c).edit().putString(KEY, o.toString()).apply()
        val js = c.getSystemService(JobScheduler::class.java)
        js.schedule(JobInfo.Builder(JOB, ComponentName(c, OfflineJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build())
        notify(c, "No internet — I'll call you as soon as you're back online.")
    }

    fun held(c: Context): JSONObject? = sp(c).getString(KEY, null)?.let { try { JSONObject(it) } catch (_: Exception) { null } }

    fun clear(c: Context) {
        sp(c).edit().remove(KEY).apply()
        try { c.getSystemService(NotificationManager::class.java).cancel(JOB) } catch (_: Exception) { }
    }

    /** Short line for the home screen, or null. */
    fun status(c: Context): String? = held(c)?.let {
        "Waiting for internet: call from " + SimpleDateFormat("HH:mm", Locale.US).format(Date(it.optLong("at")))
    }

    /** Back online: ring the held call (respecting classes and quiet time like a normal call). */
    fun deliver(c: Context): Boolean {
        val o = held(c) ?: return true
        if (!online(c)) return false
        clear(c)
        val age = System.currentTimeMillis() - o.optLong("at")
        if (age > MAX_AGE) return true
        val mode = o.optString("mode")
        val missed = SimpleDateFormat("HH:mm", Locale.US).format(Date(o.optLong("at")))
        val reason = o.optString("reason").let { r ->
            (if (r.isBlank()) "" else "$r. ") + "This call was due at $missed but he had no internet — mention it in a few words."
        }
        if (mode != Scheduler.MODE_WAKE) {
            if (System.currentTimeMillis() < Prefs.quietUntil(c)) return true
            Schedule.busyAt(c, System.currentTimeMillis())?.let { b ->
                Prefs.setPlannedCalls(c, Prefs.plannedCalls(c) + (b.end + 60_000L to Report.AUTO + reason))
                Scheduler.schedulePlanned(c); return true
            }
        } else {
            Prefs.setOneOffWake(c, true)
            Prefs.setSnoozes(c, 0)
        }
        Prefs.setCurrentReason(c, reason)
        RingActivity.showIncoming(c, if (mode == Scheduler.MODE_CHECK) Scheduler.MODE_PLANNED else mode, false)
        return true
    }

    private fun notify(c: Context, text: String) {
        try {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26)
                nm.createNotificationChannel(NotificationChannel("offline", "Waiting for internet", NotificationManager.IMPORTANCE_LOW))
            val n = android.app.Notification.Builder(c, "offline")
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("WakeCall")
                .setContentText(text)
                .setOngoing(false)
                .build()
            nm.notify(JOB, n)
        } catch (_: Exception) { }
    }
}

class OfflineJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean {
        Thread {
            Thread.sleep(3000) // let the connection settle (validation)
            var ok = Offline.deliver(applicationContext)
            if (!ok) { Thread.sleep(10_000); ok = Offline.deliver(applicationContext) }
            jobFinished(p, !ok)
        }.start()
        return true
    }
    override fun onStopJob(p: JobParameters) = true
}
