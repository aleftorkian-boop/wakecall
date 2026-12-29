package com.alef.wakecall

import android.app.NotificationManager
import android.content.Context
import java.util.Locale

/** One place that decides whether anything may ring. Every ring goes through [ring]. */
object Calls {
    const val ON = 0
    const val ONLY_WAKE = 1
    const val OFF = 2

    fun blocked(c: Context, wake: Boolean) = Logic.callBlocked(Prefs.callStop(c), wake)

    /** Is this planned call still allowed by the "Calls planned by Athena" switch? */
    fun wanted(c: Context, why: String) = Prefs.plannedEnabled(c) || Logic.ringsWhenPlannedOff(why)

    /** Stops or restarts everything at once. Nothing is deleted, so turning calls back on brings the plan back. */
    fun setStop(c: Context, level: Int) {
        Prefs.setCallStop(c, level)
        if (level != ON) {
            if (level == OFF) { Scheduler.cancelSnooze(c); Offline.clear(c) }
            Nudge.dropCall(c)
            try { c.getSystemService(NotificationManager::class.java).cancel(RingActivity.NOTIF_ID) } catch (_: Exception) { }
        }
        Scheduler.rescheduleAll(c)
        Mind.check(c)
        Widgets.refresh(c)
        NotionSync.syncAsync(c)
    }

    fun label(c: Context) = when (Prefs.callStop(c)) {
        OFF -> "All off, wake-ups too"
        ONLY_WAKE -> "Only wake-ups"
        else -> "On"
    }

    /** What can ring right now, in plain words. The real settings, not what someone promised. */
    fun canRing(c: Context): List<String> {
        val out = mutableListOf<String>()
        val wake = !blocked(c, true); val rest = !blocked(c, false)
        val now = System.currentTimeMillis()
        val planned = Prefs.plannedCalls(c).filter { it.first > now && wanted(c, it.second) }
        if (wake && Prefs.wakeEnabled(c)) out.add("Daily wake-up at %02d:%02d".format(Locale.US, Prefs.wakeHour(c), Prefs.wakeMin(c)))
        if (wake) planned.count { it.second.contains("wake", true) && !it.second.contains("follow-up") }.let { if (it > 0) out.add("$it one-time wake-up${if (it > 1) "s" else ""}") }
        if (rest) {
            planned.count { !it.second.contains("wake", true) }.let { if (it > 0) out.add("$it planned call${if (it > 1) "s" else ""}") }
            if (Prefs.reviewOn(c)) out.add("Evening review at ${Prefs.reviewTime(c)} (text first)")
            if (Prefs.weekPlanOn(c)) out.add("Sunday planning at ${Prefs.weekPlanTime(c)} (text first)")
            if (Prefs.checkEnabled(c)) out.add("Random check-ins (text first)")
            if ((Prefs.watchOn(c) || Prefs.nightWatchOn(c)) && Watchdog.hasAccess(c)) out.add("Surprise calls when you drift")
        }
        return out
    }

    /** The only way to make the phone ring. Returns false when he stopped calls. */
    fun ring(c: Context, mode: String, test: Boolean = false): Boolean {
        val wake = mode == Scheduler.MODE_WAKE
        if (!test && blocked(c, wake)) return false
        // Without internet a wake-up still has to wake him.
        if (wake && !Offline.online(c)) { OfflineAlarmActivity.show(c, followUp = false, test = test); return true }
        RingActivity.showIncoming(c, mode, test)
        return true
    }
}
