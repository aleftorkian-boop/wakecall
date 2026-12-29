package com.alef.wakecall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val mode = i.getStringExtra("mode") ?: Scheduler.MODE_CHECK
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
        if (mode == Scheduler.MODE_OFFLINE_TEST) { OfflineAlarmActivity.show(c, followUp = false, test = true); return }
        if (test) { Calls.ring(c, mode, true); return }
        Prefs.setCurrentReason(c, "")
        when (mode) {
            Scheduler.MODE_REVIEW, Scheduler.MODE_WEEK -> routine(c, mode)
            Scheduler.MODE_PLANNED -> planned(c)
            Scheduler.MODE_CHECK -> {
                if (!Prefs.checkEnabled(c)) return
                Scheduler.scheduleNextCheck(c)
                if (quiet(c) || Schedule.busyAt(c, System.currentTimeMillis()) != null) return
                Nudge.send(c, "What are you on right now?")
            }
            else -> {
                // Daily wake-up, or a snooze of a one-off wake-up call. Stale alarms never ring once that is switched off.
                if (!Prefs.wakeEnabled(c) && !Prefs.oneOffWake(c)) return
                if (Prefs.wakeEnabled(c)) Scheduler.scheduleWake(c)
                wakeUp(c)
            }
        }
    }

    /**
     * A sleeping phone often needs a few seconds to get its connection back. Wait up to 12 s for it,
     * so he gets the real talk when there is internet, and the offline alarm only when there really isn't.
     */
    private fun wakeUp(c: Context, followUp: Boolean = false) {
        val app = c.applicationContext
        val pending = goAsync()
        Thread {
            try {
                var n = 0
                while (!Offline.online(app) && n++ < 12) Thread.sleep(1000)
                if (!followUp) Calls.ring(app, Scheduler.MODE_WAKE)
                else if (Offline.online(app)) RingActivity.showIncoming(app, Scheduler.MODE_PLANNED, false)
                else OfflineAlarmActivity.show(app, followUp = true, test = false)
            } finally { pending.finish() }
        }.start()
    }

    private fun quiet(c: Context) = System.currentTimeMillis() < Prefs.quietUntil(c)

    /** Evening review and Sunday planning: a text first. */
    private fun routine(c: Context, mode: String) {
        Scheduler.scheduleRoutines(c)
        if (quiet(c)) return
        val now = System.currentTimeMillis()
        // Sunday: the week-planning call also does the evening review — one call, not two.
        val sunday = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) == java.util.Calendar.SUNDAY
        if (mode == Scheduler.MODE_REVIEW && sunday && Prefs.weekPlanOn(c)) return
        // He already did today's review himself.
        if (mode == Scheduler.MODE_REVIEW && Prefs.reviewedDay(c) == Review.today()) return
        // Just talked in the last 45 min, or a planned call rings within 30 min? That call covers it.
        if (now - Prefs.lastCallEnd(c) < 45 * 60_000L) return
        if (Prefs.plannedCalls(c).any { it.first in now..(now + 30 * 60_000L) && Calls.wanted(c, it.second) }) return
        val reason = if (mode == Scheduler.MODE_WEEK)
            "Evening review + week planning: what got done today, then next week — classes, exams, shifts, tasks — and set the plan + tomorrow's alarm time"
            else "Evening review: what got done today, what moves, and tomorrow's plan + alarm time"
        // In class/busy right now? When it ends.
        Schedule.busyAt(c, now)?.let { b -> later(c, b.end + 60_000L, Report.AUTO + reason); return }
        routineText(c, reason)
    }

    private fun routineText(c: Context, reason: String) {
        if (reason.contains("week planning")) Nudge.send(c, reason, body = "Ten minutes to plan next week?")
        else Nudge.send(c, reason, review = true)
    }

    private fun later(c: Context, at: Long, reason: String) {
        Prefs.setPlannedCalls(c, Prefs.plannedCalls(c) + (at to reason))
        Scheduler.schedulePlanned(c)
    }

    private fun planned(c: Context) {
        val reason = Scheduler.popPlanned(c) ?: return
        val now = System.currentTimeMillis()
        val wake = reason.contains("wake", ignoreCase = true)
        val followUp = reason.contains("follow-up")
        val asked = reason.startsWith(Report.ASKED)
        if (quiet(c) && !wake) return
        // Don't ring twice in a row: his own requests and wake-ups still ring; others wait 15 min after the last call.
        if (!wake && !asked && now - Prefs.lastCallEnd(c) < 10 * 60_000L) { later(c, Prefs.lastCallEnd(c) + 15 * 60_000L, reason); return }
        // Never interrupt a class with a check-in (wake-ups and calls he asked for still ring).
        if (!wake && !asked) Schedule.busyAt(c, now)?.let { b -> later(c, b.end + 60_000L, reason); return }

        if (followUp) {
            if (Calls.blocked(c, wake = true)) return
            Prefs.setCurrentReason(c, reason)
            wakeUp(c, followUp = true)
            return
        }
        if (wake) {
            // The daily wake-up already covers this morning? Don't ring twice.
            if (Prefs.wakeEnabled(c) && !reason.startsWith(Report.AUTO)) {
                val daily = java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, Prefs.wakeHour(c)); set(java.util.Calendar.MINUTE, Prefs.wakeMin(c))
                }.timeInMillis
                if (kotlin.math.abs(now - daily) < 20 * 60_000L) return
            }
            // A planned call about waking up rings as a real wake-up call.
            Prefs.setCurrentReason(c, reason)
            Prefs.setOneOffWake(c, true)
            Prefs.setSnoozes(c, 0)
            wakeUp(c)
            return
        }
        if (Logic.ringsDirectly(reason)) {
            Prefs.setCurrentReason(c, Logic.cleanReason(reason).let { if (asked) Report.ASKED + it else it })
            if (Calls.blocked(c, wake = false)) return
            // No internet: his own request rings when he's back online; after a text there is nothing more to do.
            if (!Offline.online(c)) { if (asked) Offline.hold(c, Scheduler.MODE_PLANNED, reason); return }
            Calls.ring(c, Scheduler.MODE_PLANNED)
            return
        }
        if (Logic.cleanReason(reason).startsWith("Evening review")) routineText(c, reason) else Nudge.send(c, reason)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Scheduler.rescheduleAll(c)
        NotionSync.schedulePeriodic(c)
    }
}
