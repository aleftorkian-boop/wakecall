package com.alef.wakecall

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * A text before a call. He can answer in the notification, open the review or the chat, or ask for the call.
 * Only if he ignores it for 10 minutes does she ring, once.
 */
object Nudge {
    private const val CH = "athena_texts_v1"
    private const val CH_QUIET = "athena_texts_quiet_v1"
    const val ID = 61
    private const val WAIT_MS = 10 * 60_000L
    const val KEY_REPLY = "reply"

    private fun channels(nm: NotificationManager) {
        if (nm.getNotificationChannel(CH) == null)
            nm.createNotificationChannel(NotificationChannel(CH, "Texts from Athena", NotificationManager.IMPORTANCE_HIGH))
        if (nm.getNotificationChannel(CH_QUIET) == null)
            nm.createNotificationChannel(NotificationChannel(CH_QUIET, "Texts from Athena (calls stopped)", NotificationManager.IMPORTANCE_LOW))
    }

    /** review = opens the face-to-face review instead of the chat. */
    fun send(c: Context, why: String, review: Boolean = false, body: String = "") {
        val n = if (review) Review.count(c) else 0
        // Nothing to go over: just ask about tomorrow, in the chat.
        if (review && n == 0) { send(c, why, body = "Anything new for tomorrow?"); return }
        val reason = Logic.cleanReason(why)
        val spar = reason.startsWith("Spar:", ignoreCase = true)
        val text = body.ifBlank { if (review) {
            "$n thing${if (n > 1) "s" else ""} to go over before tomorrow. About a minute."
        } else Logic.nudgeText(why) }
        // "How are you?" never turns into a ringing phone.
        val personal = Logic.isPersonal(reason)
        val callLater = !personal && !Calls.blocked(c, wake = false)
        Prefs.setNudge(c, JSONObject().put("why", reason).put("at", System.currentTimeMillis()).put("review", review).toString())

        val nm = c.getSystemService(NotificationManager::class.java)
        channels(nm)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val callIntent = Intent(c, LiveCallActivity::class.java).putExtra("mode", Scheduler.MODE_PLANNED).putExtra("reason", reason)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(c, 610, when {
            review -> Intent(c, ReviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            spar -> callIntent
            else -> Intent(c, ManagerChatActivity::class.java).putExtra("opener", text).putExtra("personal", personal).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }, flags)
        val b = Notification.Builder(c, if (callLater || personal) CH else CH_QUIET)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Athena")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(Notification.Builder(c, CH).setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("Athena").setContentText("Sent you a text").build())
            .setContentIntent(open)
            .setAutoCancel(true)
        if (!review && !spar) {
            // Inline reply needs a mutable intent; it is explicit, so nobody else can catch it.
            val replyPi = PendingIntent.getBroadcast(c, 611, Intent(c, NudgeReceiver::class.java).putExtra("why", reason),
                PendingIntent.FLAG_UPDATE_CURRENT or (if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))
            b.addAction(Notification.Action.Builder(null, "Reply", replyPi)
                .addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel("Answer Athena").build()).build())
        }
        if (!spar) b.addAction(Notification.Action.Builder(null, if (personal) "Talk" else "Talk instead", PendingIntent.getActivity(c, 612, callIntent, flags)).build())
        try { nm.notify(ID, b.build()) } catch (_: Exception) { }

        if (callLater) {
            Prefs.setPlannedCalls(c, Prefs.plannedCalls(c).filter { !it.second.contains(Logic.AFTER_TEXT.trim()) } +
                (System.currentTimeMillis() + WAIT_MS to Report.AUTO + Logic.AFTER_TEXT + reason))
            Scheduler.schedulePlanned(c)
        }
    }

    /** Cancels only the call that would follow the text. */
    fun dropCall(c: Context) {
        val l = Prefs.plannedCalls(c)
        val keep = l.filter { !it.second.contains(Logic.AFTER_TEXT.trim()) }
        if (keep.size != l.size) { Prefs.setPlannedCalls(c, keep); Scheduler.schedulePlanned(c) }
    }

    /** He reacted: no call, no notification. */
    fun answered(c: Context, keepNotification: Boolean = false) {
        dropCall(c)
        Prefs.setNudge(c, "")
        if (!keepNotification) try { c.getSystemService(NotificationManager::class.java).cancel(ID) } catch (_: Exception) { }
    }

    /** Her answer to an inline reply, in the same notification. */
    fun show(c: Context, text: String) {
        val nm = c.getSystemService(NotificationManager::class.java)
        channels(nm)
        val open = PendingIntent.getActivity(c, 613, Intent(c, ManagerChatActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            nm.notify(ID, Notification.Builder(c, CH_QUIET).setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("Athena").setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open).setAutoCancel(true).build())
        } catch (_: Exception) { }
    }
}

class NudgeReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val text = RemoteInput.getResultsFromIntent(i)?.getCharSequence(Nudge.KEY_REPLY)?.toString()?.trim().orEmpty()
        if (text.isBlank()) return
        Prefs.setPersonal(c, Logic.isPersonal(i.getStringExtra("why") ?: ""))
        val app = c.applicationContext
        val why = i.getStringExtra("why") ?: ""
        Nudge.answered(app, keepNotification = true)
        Nudge.show(app, "You: $text\n…")
        val pending = goAsync()
        Thread {
            try {
                val r = Talk.ask(app, text, about = why)
                Nudge.show(app, r.text + (if (r.note.isBlank()) "" else "\n${r.note}"))
            } catch (_: Exception) { Nudge.show(app, "Something went wrong. Open the chat and try again.") }
            finally { pending.finish() }
        }.start()
    }
}
