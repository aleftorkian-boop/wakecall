package com.alef.wakecall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val mode = i.getStringExtra("mode") ?: Scheduler.MODE_CHECK
        if (mode == Scheduler.MODE_CHECK) Scheduler.scheduleNextCheck(c) else Scheduler.scheduleWake(c)
        RingActivity.showIncoming(c, mode)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Scheduler.rescheduleAll(c)
    }
}
