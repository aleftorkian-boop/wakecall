package com.alef.wakecall

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** Long-press the side key (Athena as the phone's digital assistant) → straight into a live call. */
class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val i = if (Prefs.apiKey(this).isBlank()) Intent(this, MainActivity::class.java)
        else if (Prefs.geminiKey(this).isNotBlank()) {
            Manager.prefetch(this, Scheduler.MODE_CALL)
            Intent(this, LiveCallActivity::class.java).putExtra("mode", Scheduler.MODE_CALL)
        } else Intent(this, CallActivity::class.java).putExtra("mode", Scheduler.MODE_CALL)
        startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}
