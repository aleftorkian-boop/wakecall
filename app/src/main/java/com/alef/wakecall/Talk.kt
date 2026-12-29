package com.alef.wakecall

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** One way to write to Athena, from the quick sheet, a notification or the chat. Claude when there is internet, the phone itself when not. */
object Talk {
    /** A change that waits for his tap. */
    class Change(val label: String, val apply: (Context) -> String)
    class Reply(val text: String, val note: String = "", val change: Change? = null)

    private fun save(c: Context, role: String, text: String) { val a = Prefs.mgrChat(c); a.put(JSONObject().put("r", role).put("t", text)); Prefs.setMgrChat(c, a) }

    /** Blocking. about = the text of hers he is answering. */
    fun ask(c: Context, text: String, about: String = ""): Reply {
        Nudge.dropCall(c)
        save(c, "user", text)
        val r = if (Prefs.apiKey(c).isBlank() || !Offline.online(c)) offline(c, text) else online(c, text, about) ?: offline(c, text)
        save(c, "assistant", r.text + (if (r.note.isBlank()) "" else " ${r.note}"))
        return r
    }

    /** null = Claude couldn't be reached. */
    private fun online(c: Context, text: String, about: String): Reply? {
        val hist = Prefs.mgrChat(c)
        val msgs = (maxOf(0, hist.length() - 12) until hist.length()).map { hist.getJSONObject(it) }
            .map { (if (it.optString("r") == "user") "user" else "assistant") to it.optString("t") }.dropWhile { it.first != "user" }.toMutableList()
        if (msgs.isEmpty()) msgs.add("user" to text)
        if (about.isNotBlank()) msgs[msgs.size - 1] = "user" to "[Answering your text \"$about\"] $text"
        val r = Claude.chat(c, Manager.chatSystem(c), msgs, 1500)
        if (r.startsWith("[ERROR]")) return null
        val shown = r.substringBefore(Report.MARK).substringBefore(Claude.STOP_TAG).trim().removeSuffix("```").trim().replace("**", "")
        val p = if (r.contains(Report.MARK)) Report.parse(r) else null
        if (p == null) return Reply(shown.ifBlank { "I didn't get that. Say it another way?" }, if (r.contains(Report.MARK)) "(The change couldn't be read, so nothing was changed.)" else "")
        if (!Report.needsPermission(p)) { Report.apply(c, p); NotionSync.syncAsync(c); return Reply(shown.ifBlank { "Done." }, "✓ " + p.summary.replace("\n", " · ")) }
        val rest = Report.withoutSettings(p)
        if (rest != null) { Report.apply(c, rest); NotionSync.syncAsync(c) }
        val only = JSONObject(); p.json.optJSONObject("settings")?.let { only.put("settings", it) }; p.json.optJSONObject("wake_daily")?.let { only.put("wake_daily", it) }
        val st = Report.parse(Report.MARK + only.toString()) ?: return Reply(shown.ifBlank { "Done." })
        // From a notification there is no button, so the app keeps it until he opens it.
        Prefs.setPendingUpdate(c, only.toString())
        return Reply(shown.ifBlank { "Is this right?" }, "Needs your OK in the app.", Change(st.summary.replace("\n", ", ")) { x ->
            Report.apply(x, st); Prefs.setPendingUpdate(x, ""); NotionSync.syncAsync(x); "Done." })
    }

    /** No internet, or Claude can't be reached. */
    fun offline(c: Context, text: String): Reply {
        // Plain questions need no AI at all.
        Logic.quick(text)?.let { q -> run(c, JSONObject(q as Map<*, *>), text)?.let { return it } }
        val j = if (LocalBrain.installed(c)) LocalBrain.command(c, text) else null
        val r = j?.let { run(c, it, text) }
        if (r != null) return r
        Prefs.addLater(c, "He typed this without internet: $text")
        CatchUpJob.schedule(c)
        // Say why, so a broken Gemma doesn't look like a missing connection.
        val gemma = if (LocalBrain.installed(c) && j == null) " Gemma didn't answer." else ""
        return Reply("${if (Offline.online(c)) "I can't reach Claude" else "No internet"}.$gemma I saved it for Claude. I can still answer \"what now\", \"what's on tomorrow\" or \"am I free Thursday at 19:30\".")
    }

    /** Carries out a command Gemma wrote. The app looks everything up itself; changes wait for his tap. null = not understood. */
    fun run(c: Context, j: JSONObject, original: String = ""): Reply? {
        val dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK) - 1
        val off = Logic.dayOffset(j.optString("day"), dow); val min = Logic.humanTime(j.optString("time"), original)
        val said = j.optString("task").trim()
        fun find(): Tasks.T? { val open = Tasks.open(c); return Logic.match(said, open.map { it.text })?.let { open[it] } }
        fun which(): Reply { val l = Tasks.open(c).take(4).joinToString("\n") { "• ${it.text}" }
            return Reply(if (l.isBlank()) "You have no open tasks." else "I'm not sure which one you mean:\n$l") }
        val nowMin = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
        return when (j.optString("do").lowercase(Locale.US)) {
            "hi" -> Reply("Hi. No connection right now, so I only know what's on your phone. ${Answers.now(c)}")
            "now", "next" -> Reply(Answers.now(c))
            "day" -> Reply(Answers.forDay(c, off ?: 0))
            "free" -> Reply(Answers.free(c, off ?: 0, min))
            "done" -> { val t = find() ?: return which(); Reply("Finished?", change = Change("Mark done: ${t.text}") { x -> Tasks.setDone(x, t.text, true); "Marked done." }) }
            "move" -> {
                val t = find() ?: return which()
                if (off == null && min == null) return Reply("Move it to when? Give me a day or a time.")
                val day = when { off != null -> Answers.day(off); t.day != null && t.day!! >= Answers.day(0) -> t.day!!; else -> Answers.day(0) }
                val time = min ?: t.min
                if (day == Answers.day(0) && time != null && time <= nowMin) return Reply("That time has already passed today. When instead?")
                val due = day + (time?.let { " " + Logic.hm(it) } ?: "")
                Reply("Move it?", change = Change("${t.text} → ${nice(due)}") { x -> Tasks.setDue(x, t.text, due); "Moved to ${nice(due)}." })
            }
            "add" -> {
                if (said.length < 3) return null
                val due = if (off == null && min == null) "" else Answers.day(off ?: if (min != null && min <= nowMin) 1 else 0) + (min?.let { " " + Logic.hm(it) } ?: "")
                Reply("Add this?", change = Change(said + (if (due.isBlank()) "" else " · ${nice(due)}")) { x -> Tasks.add(x, said.replaceFirstChar { it.uppercase() }, due); "Added." })
            }
            "stop_calls" -> Reply("Stop calls?", change = Change("Stop all calls except wake-ups") { x -> Calls.setStop(x, Calls.ONLY_WAKE); "Calls are off. Wake-ups still ring." })
            else -> null
        }
    }

    private fun nice(due: String): String = try {
        val d = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(due.take(10))!!
        val name = when (due.take(10)) { Answers.day(0) -> "today"; Answers.day(1) -> "tomorrow"; else -> SimpleDateFormat("EEE d MMM", Locale.US).format(d) }
        name + due.drop(10)
    } catch (_: Exception) { due }

    @Volatile private var flushing = false

    /** Blocking. Hands everything he wrote offline to Claude once there is internet. */
    fun flush(c: Context) {
        if (flushing || Prefs.apiKey(c).isBlank() || !Offline.online(c)) return
        val a = Prefs.later(c); val n = a.length()
        if (n == 0) return
        flushing = true
        try {
            val f = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val text = (0 until n).joinToString("\n") { val o = a.getJSONObject(it); "- ${f.format(Date(o.optLong("t")))}: ${o.optString("x")}" }
            val r = Manager.applyInstruction(c, "These came in earlier, some without internet. Sort them into his tasks, schedule and plan (times are relative to when he wrote them; skip calls whose time has passed):\n$text", "")
            if (r.startsWith("Couldn't reach")) return
            Prefs.dropLater(c, n)
            Prefs.addNote(c, f.format(Date()) + ": Sorted $n message(s) he left offline. " + r.take(140))
        } finally { flushing = false }
    }
}
