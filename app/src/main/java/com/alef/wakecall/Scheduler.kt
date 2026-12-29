package com.alef.wakecall

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar
import kotlin.random.Random

object Scheduler {
    const val MODE_WAKE = "wake"
    const val MODE_CHECK = "checkin"
    const val MODE_CALL = "user_call"
    const val MODE_PLANNED = "planned"
    /** The face-to-face review on the screen (not a call). */
    const val MODE_FACE = "face_review"
    /** Test of the alarm that needs no internet. */
    const val MODE_OFFLINE_TEST = "wake_offline_test"

    private const val REQ_WAKE = 1
    private const val REQ_CHECK = 2
    private const val REQ_SNOOZE = 3
    private const val REQ_PLANNED = 4
    private const val REQ_REVIEW = 5
    private const val REQ_WEEK = 6
    private const val REQ_REPORT = 7
    const val MODE_REPORT = "routine_report"
    const val MODE_REVIEW = "routine_review"
    const val MODE_WEEK = "routine_week"

    private fun pi(c: Context, mode: String, req: Int, test: Boolean = false): PendingIntent =
        PendingIntent.getBroadcast(
            c, req,
            Intent(c, AlarmReceiver::class.java).putExtra("mode", mode).putExtra("test", test),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun set(c: Context, at: Long, mode: String, req: Int, test: Boolean = false) {
        val am = c.getSystemService(AlarmManager::class.java)
        val op = pi(c, mode, req, test)
        try {
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                val show = PendingIntent.getActivity(
                    c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
                )
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), op)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
        }
    }

    private fun cancel(c: Context, req: Int) {
        c.getSystemService(AlarmManager::class.java).cancel(pi(c, "", req))
    }

    fun rescheduleAll(c: Context) {
        scheduleWake(c)
        scheduleNextCheck(c)
        schedulePlanned(c)
        scheduleRoutines(c)
        Watchdog.schedule(c)
    }

    /** Secretary routine: daily evening review + Sunday week planning. */
    fun scheduleRoutines(c: Context) {
        fun next(time: String, sundayOnly: Boolean): Long {
            val (h, m) = time.split(":").map { it.toIntOrNull() ?: 0 }
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis() + 5_000) add(Calendar.DAY_OF_YEAR, 1)
                if (sundayOnly) while (get(Calendar.DAY_OF_WEEK) != Calendar.SUNDAY) add(Calendar.DAY_OF_YEAR, 1)
            }
            return cal.timeInMillis
        }
        if (Prefs.reviewOn(c)) set(c, next(Prefs.reviewTime(c), false), MODE_REVIEW, REQ_REVIEW) else cancel(c, REQ_REVIEW)
        if (Prefs.weekPlanOn(c)) set(c, next(Prefs.weekPlanTime(c), true), MODE_WEEK, REQ_WEEK) else cancel(c, REQ_WEEK)
        set(c, next("20:00", true), MODE_REPORT, REQ_REPORT) // weekly report, written before the Sunday planning call
    }

    /** Arm the alarm for the earliest call Claude planned. */
    fun schedulePlanned(c: Context) {
        val now = System.currentTimeMillis()
        val q = Prefs.plannedCalls(c).filter { it.first > now + 15_000 }
        Prefs.setPlannedCalls(c, q)
        // "Calls planned by Athena" off silences only her own ideas, never a call or wake-up he asked for.
        val first = q.firstOrNull { Calls.wanted(c, it.second) }
        if (first == null) { cancel(c, REQ_PLANNED); return }
        set(c, first.first, MODE_PLANNED, REQ_PLANNED)
    }

    /** Called when a planned call fires: remove it from the queue and remember why it was planned. */
    fun popPlanned(c: Context): String? {
        val now = System.currentTimeMillis()
        val all = Prefs.plannedCalls(c)
        val due = all.filter { it.first <= now + 2 * 60_000 }
        Prefs.setPlannedCalls(c, all - due.toSet())
        schedulePlanned(c)
        return due.lastOrNull { Calls.wanted(c, it.second) }?.second
    }

    /** Move a time Claude picked inside the allowed call hours. */
    fun clampToWindow(c: Context, wanted: Long): Long {
        val s = Prefs.checkStart(c).coerceIn(0, 23)
        val e = Prefs.checkEnd(c).coerceIn(s + 1, 24)
        var t = maxOf(wanted, System.currentTimeMillis() + 10 * 60_000L)
        val cal = Calendar.getInstance().apply { timeInMillis = t }
        val h = cal.get(Calendar.HOUR_OF_DAY)
        if (h < s || h >= e) {
            if (h >= e) cal.add(Calendar.DAY_OF_YEAR, 1)
            cal.set(Calendar.HOUR_OF_DAY, s); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0)
            t = cal.timeInMillis + (Random.nextDouble() * 20 * 60_000).toLong()
        }
        return t
    }

    /** Returns the wake time in millis, or null if disabled. */
    fun scheduleWake(c: Context): Long? {
        if (!Prefs.wakeEnabled(c)) { cancel(c, REQ_WAKE); return null }
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, Prefs.wakeHour(c))
            set(Calendar.MINUTE, Prefs.wakeMin(c))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 5_000) add(Calendar.DAY_OF_YEAR, 1)
        }
        set(c, cal.timeInMillis, MODE_WAKE, REQ_WAKE)
        return cal.timeInMillis
    }

    private fun at(dayOffset: Int, hour: Int): Long = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, dayOffset)
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** Picks a random time for the next check-in inside the window. Returns it, or null if disabled. */
    fun scheduleNextCheck(c: Context): Long? {
        if (!Prefs.checkEnabled(c)) { cancel(c, REQ_CHECK); return null }
        val s = Prefs.checkStart(c).coerceIn(0, 23)
        val e = Prefs.checkEnd(c).coerceIn(s + 1, 24)
        val n = Prefs.checksPerDay(c).coerceIn(1, 8)
        val avg = (e - s) * 3_600_000L / n
        val now = System.currentTimeMillis()
        val todayStart = at(0, s)
        val todayEnd = at(0, e)
        var t = if (now < todayStart) {
            todayStart + (Random.nextDouble() * avg).toLong()
        } else {
            now + (avg * 0.4 + Random.nextDouble() * avg * 1.2).toLong()
        }
        if (t < now + 20 * 60_000L) t = now + 20 * 60_000L
        if (t > todayEnd) t = at(1, s) + (Random.nextDouble() * avg).toLong()
        set(c, t, MODE_CHECK, REQ_CHECK)
        return t
    }

    const val MAX_SNOOZES = 3

    /** Snooze only real wake-up calls, at most MAX_SNOOZES times in a row. Returns true if snoozed. */
    /** Check-in at a time Claude picked, moved inside the allowed window if needed. */
    fun scheduleCheckAt(c: Context, wanted: Long) {
        val s = Prefs.checkStart(c).coerceIn(0, 23)
        val e = Prefs.checkEnd(c).coerceIn(s + 1, 24)
        var t = maxOf(wanted, System.currentTimeMillis() + 15 * 60_000L)
        val cal = Calendar.getInstance().apply { timeInMillis = t }
        val h = cal.get(Calendar.HOUR_OF_DAY)
        if (h < s || h >= e) {
            if (h >= e) cal.add(Calendar.DAY_OF_YEAR, 1)
            cal.set(Calendar.HOUR_OF_DAY, s); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0)
            t = cal.timeInMillis + (Random.nextDouble() * 30 * 60_000).toLong()
        }
        set(c, t, MODE_CHECK, REQ_CHECK)
    }

    fun snoozeWake(c: Context, minutes: Int, test: Boolean): Boolean {
        if (test || Calls.blocked(c, wake = true) || !(Prefs.wakeEnabled(c) || Prefs.oneOffWake(c))) return false
        val n = Prefs.snoozes(c)
        if (n >= MAX_SNOOZES) { Prefs.setSnoozes(c, 0); Prefs.setOneOffWake(c, false); return false }
        Prefs.setSnoozes(c, n + 1)
        set(c, System.currentTimeMillis() + minutes * 60_000L, MODE_WAKE, REQ_SNOOZE)
        return true
    }

    fun cancelSnooze(c: Context) {
        Prefs.setSnoozes(c, 0)
        Prefs.setOneOffWake(c, false)
        cancel(c, REQ_SNOOZE)
    }

    fun testIn(c: Context, mode: String, seconds: Int) {
        set(c, System.currentTimeMillis() + seconds * 1000L, mode, REQ_SNOOZE, test = true)
    }
}
