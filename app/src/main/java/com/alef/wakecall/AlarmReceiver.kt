package com.alef.wakecall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        var mode = i.getStringExtra("mode") ?: Scheduler.MODE_CHECK
        val test = i.getBooleanExtra("test", false)
        if (!test) Prefs.setCurrentReason(c, "")
        if (!test) {
            // Stale alarms (e.g. old snoozes) never ring once that feature is switched off.
            if (mode == Scheduler.MODE_PLANNED) {
                if (!Prefs.plannedEnabled(c)) return
                val reason = Scheduler.popPlanned(c)
                val quiet = System.currentTimeMillis() < Prefs.quietUntil(c)
                if (quiet && !reason.contains("wake", ignoreCase = true)) return
                Prefs.setCurrentReason(c, reason)
                // A planned call about waking up rings as a real wake-up call.
                if (reason.contains("wake", ignoreCase = true)) {
                    Prefs.setOneOffWake(c, true)
                    Prefs.setSnoozes(c, 0)
                    mode = Scheduler.MODE_WAKE
                }
            } else if (mode == Scheduler.MODE_CHECK) {
                if (!Prefs.checkEnabled(c)) return
                Scheduler.scheduleNextCheck(c)
                if (System.currentTimeMillis() < Prefs.quietUntil(c)) return
            } else {
                // Daily wake-up, or a snooze of a one-off wake-up call.
                if (!Prefs.wakeEnabled(c) && !Prefs.oneOffWake(c)) return
                if (Prefs.wakeEnabled(c)) Scheduler.scheduleWake(c)
            }
        }
        RingActivity.showIncoming(c, mode, test)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Scheduler.rescheduleAll(c)
    }
}
