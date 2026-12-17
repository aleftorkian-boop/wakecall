package com.alef.wakecall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        var mode = i.getStringExtra("mode") ?: Scheduler.MODE_CHECK
        val test = i.getBooleanExtra("test", false)
        if (mode == Watchdog.MODE) {
            val pending = goAsync()
            Thread { try { Watchdog.tick(c.applicationContext) } finally { pending.finish() } }.start()
            return
        }
        if (mode == Scheduler.MODE_REPORT) {
            Scheduler.scheduleRoutines(c)
            val pending = goAsync()
            Thread { try { Brain.weeklyReport(c.applicationContext) } finally { pending.finish() } }.start()
            return
        }
        if (!test) Prefs.setCurrentReason(c, "")
        if (!test && (mode == Scheduler.MODE_REVIEW || mode == Scheduler.MODE_WEEK)) {
            Scheduler.scheduleRoutines(c)
            if (System.currentTimeMillis() < Prefs.quietUntil(c)) return
            val nowMs = System.currentTimeMillis()
            // Sunday: the week-planning call also does the evening review — one call, not two.
            val sunday = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) == java.util.Calendar.SUNDAY
            if (mode == Scheduler.MODE_REVIEW && sunday && Prefs.weekPlanOn(c)) return
            // Just talked in the last 45 min, or a planned call rings within 30 min? That call covers it.
            if (nowMs - Prefs.lastCallEnd(c) < 45 * 60_000L) return
            if (Prefs.plannedCalls(c).any { it.first in nowMs..(nowMs + 30 * 60_000L) }) return
            val reason = if (mode == Scheduler.MODE_WEEK)
                "Evening review + week planning: what got done today, then next week — classes, exams, shifts, tasks — and set the plan + tomorrow's alarm time"
                else "Evening review: what got done today, what moves, and tomorrow's plan + alarm time"
            // In class/busy right now? Ring when it ends.
            Schedule.busyAt(c, System.currentTimeMillis())?.let { b ->
                Prefs.setPlannedCalls(c, Prefs.plannedCalls(c) + (b.end + 60_000L to Report.AUTO + reason))
                Scheduler.schedulePlanned(c); return
            }
            Prefs.setCurrentReason(c, reason)
            if (!Offline.online(c)) { Offline.hold(c, Scheduler.MODE_PLANNED, reason); return }
            RingActivity.showIncoming(c, Scheduler.MODE_PLANNED, false)
            return
        }
        if (!test) {
            // Stale alarms (e.g. old snoozes) never ring once that feature is switched off.
            if (mode == Scheduler.MODE_PLANNED) {
                if (!Prefs.plannedEnabled(c)) return
                val reason = Scheduler.popPlanned(c)
                val quiet = System.currentTimeMillis() < Prefs.quietUntil(c)
                if (quiet && !reason.contains("wake", ignoreCase = true)) return
                // Don't ring twice in a row: his own requests and wake-ups still ring; others wait 15 min after the last call.
                if (!reason.contains("wake", ignoreCase = true) && !reason.startsWith(Report.ASKED) &&
                    System.currentTimeMillis() - Prefs.lastCallEnd(c) < 10 * 60_000L) {
                    Prefs.setPlannedCalls(c, Prefs.plannedCalls(c) + (Prefs.lastCallEnd(c) + 15 * 60_000L to reason))
                    Scheduler.schedulePlanned(c); return
                }
                // Never interrupt a class with a check-in (wake-ups and calls he asked for still ring).
                if (!reason.contains("wake", ignoreCase = true) && !reason.startsWith(Report.ASKED)) {
                    Schedule.busyAt(c, System.currentTimeMillis())?.let { b ->
                        Prefs.setPlannedCalls(c, Prefs.plannedCalls(c) + (b.end + 60_000L to reason))
                        Scheduler.schedulePlanned(c); return
                    }
                }
                Prefs.setCurrentReason(c, reason)
                // The daily wake-up already covers this morning? Don't ring twice.
                if (reason.contains("wake", ignoreCase = true) && Prefs.wakeEnabled(c) && !reason.startsWith(Report.AUTO)) {
                    val cal = java.util.Calendar.getInstance()
                    val daily = (cal.clone() as java.util.Calendar).apply {
                        set(java.util.Calendar.HOUR_OF_DAY, Prefs.wakeHour(c)); set(java.util.Calendar.MINUTE, Prefs.wakeMin(c))
                    }.timeInMillis
                    if (kotlin.math.abs(System.currentTimeMillis() - daily) < 20 * 60_000L) return
                }
                // A planned call about waking up rings as a real wake-up call.
                // (The "still up?" follow-up is a normal short call; it must not start another wake-up round.)
                if (reason.contains("wake", ignoreCase = true) && !reason.contains("follow-up")) {
                    Prefs.setOneOffWake(c, true)
                    Prefs.setSnoozes(c, 0)
                    mode = Scheduler.MODE_WAKE
                }
            } else if (mode == Scheduler.MODE_CHECK) {
                if (!Prefs.checkEnabled(c)) return
                Scheduler.scheduleNextCheck(c)
                if (System.currentTimeMillis() < Prefs.quietUntil(c)) return
                if (Schedule.busyAt(c, System.currentTimeMillis()) != null) return
            } else {
                // Daily wake-up, or a snooze of a one-off wake-up call.
                if (!Prefs.wakeEnabled(c) && !Prefs.oneOffWake(c)) return
                if (Prefs.wakeEnabled(c)) Scheduler.scheduleWake(c)
            }
        }
        if (!test && !Offline.online(c)) { Offline.hold(c, mode, Prefs.currentReason(c)); return }
        RingActivity.showIncoming(c, mode, test)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Scheduler.rescheduleAll(c)
        NotionSync.schedulePeriodic(c)
    }
}
