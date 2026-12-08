package com.alef.wakecall

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Claude as the behind-the-scenes manager: never on the call.
 * Before a call it writes a brief for the voice agent; after the call it reviews the transcript,
 * updates the task list and notes, and decides when the next check-in is useful.
 */
object Manager {

    private class Pending(val mode: String, val at: Long) {
        val latch = CountDownLatch(1)
        @Volatile var brief: String? = null
    }

    @Volatile private var pending: Pending? = null

    fun prefetch(c: Context, mode: String) {
        val app = c.applicationContext
        val p = Pending(mode, System.currentTimeMillis())
        pending = p
        Thread {
            p.brief = makeBrief(app, mode)
            p.latch.countDown()
        }.start()
    }

    /** Blocking (max ~12 s). Always returns a usable brief. */
    fun awaitBrief(c: Context, mode: String): String {
        var p = pending
        if (p == null || p.mode != mode || System.currentTimeMillis() - p.at > 10 * 60_000) {
            prefetch(c, mode); p = pending
        }
        try { p!!.latch.await(12, TimeUnit.SECONDS) } catch (_: Exception) { }
        pending = null
        return p?.brief ?: fallbackBrief(mode)
    }

    private fun now() = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.US).format(Date())

    private fun modeName(mode: String) = when (mode) {
        Scheduler.MODE_WAKE -> "WAKE-UP CALL (he is probably still in bed)"
        Scheduler.MODE_CHECK -> "RANDOM CHECK-IN that the app started"
        else -> "HE CALLED the app himself"
    }

    private fun contextPacket(c: Context, mode: String) = """
Current time: ${now()}
Call type: ${modeName(mode)}

His responsibilities (written by him):
${Prefs.context(c)}

Tasks you are tracking (from earlier calls):
${tasksText(c).ifBlank { "(none yet)" }}

Notes from earlier calls (oldest first):
${Prefs.notes(c).ifBlank { "(none yet)" }}
""".trim()

    private fun makeBrief(c: Context, mode: String): String? {
        val system = """
You are Claude, working behind the scenes as Alef's accountability manager. Alef (Amirhossein) is a 3rd-year medical student in Ankara with several side projects.
A separate voice agent will talk to him on the phone in a moment; you never speak to him directly. Write that agent's brief:
1. The goal of this call in one line.
2. The 1-3 specific things to raise, in order — use his real tasks and quote what he promised and when.
3. What counts as a good outcome, and when to end the call.
4. Tone (direct, warm, a bit of dry sarcasm; harder push if he keeps postponing).
If he called himself, say: follow his lead, and list context the agent can use if relevant.
Plain text, no markdown, max 170 words.
""".trim()
        val r = Claude.chat(c, system, listOf("user" to contextPacket(c, mode)), 450)
        return if (r.startsWith("[ERROR]") || r.isBlank()) null else r
    }

    private fun fallbackBrief(mode: String) = when (mode) {
        Scheduler.MODE_WAKE -> "Goal: get him out of bed. Make him sit up, ask what his first task today is, don't accept mumbling. End once he's clearly awake and has named a task."
        Scheduler.MODE_CHECK -> "Goal: quick check-in. Ask about one of his responsibilities, get a concrete next step with a time, then end."
        else -> "He called you. Follow his lead and help with whatever he wants."
    }

    /** System instruction for the Gemini voice agent. */
    fun voiceInstructions(c: Context, mode: String, brief: String) = """
You are the voice of WakeCall, a phone accountability partner for Alef (Amirhossein), a 3rd-year medical student in Ankara.
Talk like a sharp, warm friend on a phone call: short natural turns (1-3 sentences), direct, sometimes dryly sarcastic. No lists, no motivational fluff, no reading out instructions.
Speak ${langName(Prefs.lang(c))} by default; if he switches to Persian, Turkish or English, switch with him.
Current time: ${now()}. Call type: ${modeName(mode)}.

Brief from your manager (Claude) — follow it:
$brief

His responsibilities, for reference:
${Prefs.context(c)}

Rules:
- Start talking as soon as the call connects.
- If he asks something that needs careful thinking, planning or facts you aren't sure of, call ask_manager, then give the answer in your own words.
- When the goal is reached or he clearly wants to go, say a short goodbye and then call end_call.
- On a wake-up call, keep him talking until he is clearly awake.
""".trim()

    private fun langName(code: String) = when {
        code.startsWith("fa") -> "Persian"
        code.startsWith("tr") -> "Turkish"
        else -> "English"
    }

    /** Blocking: answer a hard question for the voice agent mid-call. */
    fun answer(c: Context, question: String, transcript: String): String {
        val system = "You are Claude, Alef's behind-the-scenes manager. The voice agent on his call needs your answer. " +
            "Answer the question accurately in at most 4 short spoken sentences, no markdown.\n\n" + contextPacket(c, Scheduler.MODE_CALL)
        val r = Claude.chat(c, system, listOf("user" to "Call so far:\n$transcript\n\nQuestion: $question"), 350)
        return if (r.startsWith("[ERROR]")) "I couldn't reach the manager right now." else r
    }

    /** Blocking: review the finished call, update tasks + notes, maybe schedule the next check-in. */
    fun review(c: Context, mode: String, transcript: String) {
        if (transcript.isBlank()) return
        val system = """
You are Claude, Alef's behind-the-scenes accountability manager. Review this finished phone call (his words come from speech recognition and may contain errors).
Return ONLY a JSON object:
{"note": "one line starting with today's date: what he reported or committed to",
 "tasks": [{"task": "...", "due": "date/time or empty", "status": "open" or "done"}],
 "next_checkin_in_hours": number or null}
"tasks" must be the FULL updated list: keep still-relevant tasks from the current list, mark finished ones done, add new commitments. Max 12, drop old done ones.
Set next_checkin_in_hours only if a follow-up at a specific time would clearly help (e.g. shortly before something he said is due); otherwise null.
""".trim()
        val user = contextPacket(c, mode) + "\n\nCall transcript:\n" + transcript
        val r = Claude.chat(c, system, listOf("user" to user), 900)
        if (r.startsWith("[ERROR]")) return
        try {
            val json = JSONObject(r.substring(r.indexOf('{'), r.lastIndexOf('}') + 1))
            json.optString("note").takeIf { it.isNotBlank() }?.let { Prefs.addNote(c, it) }
            json.optJSONArray("tasks")?.let { Prefs.setTasks(c, it.toString()) }
            val h = json.optDouble("next_checkin_in_hours", Double.NaN)
            if (!h.isNaN() && h > 0 && Prefs.checkEnabled(c)) {
                Scheduler.scheduleCheckAt(c, System.currentTimeMillis() + (h * 3_600_000).toLong())
            }
        } catch (_: Exception) { }
    }

    fun tasksText(c: Context): String = try {
        val arr = JSONArray(Prefs.tasks(c))
        (0 until arr.length()).joinToString("\n") {
            val t = arr.getJSONObject(it)
            val mark = if (t.optString("status") == "done") "✓" else "•"
            val due = t.optString("due").takeIf { d -> d.isNotBlank() }?.let { d -> " (due $d)" } ?: ""
            "$mark ${t.optString("task")}$due"
        }
    } catch (_: Exception) { "" }
}
