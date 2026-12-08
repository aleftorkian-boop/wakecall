package com.alef.wakecall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val mode = i.getStringExtra("mode") ?: Scheduler.MODE_CHECK
        val test = i.getBooleanExtra("test", false)
        if (!test) Prefs.setCurrentReason(c, "")
        if (!test) {
            // Stale alarms (e.g. old snoozes) never ring once that feature is switched off.
            if (mode == Scheduler.MODE_PLANNED) {
                if (!Prefs.plannedEnabled(c)) return
                Prefs.setCurrentReason(c, Scheduler.popPlanned(c))
            } else if (mode == Scheduler.MODE_CHECK) {
                if (!Prefs.checkEnabled(c)) return
                Scheduler.scheduleNextCheck(c)
            } else {
                if (!Prefs.wakeEnabled(c)) return
                Scheduler.scheduleWake(c)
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
