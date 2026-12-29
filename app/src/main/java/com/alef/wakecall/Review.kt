package com.alef.wakecall

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** His to-dos, always looked up by text: the list can change behind an open screen. */
object Tasks {
    data class T(val text: String, val due: String, val done: Boolean) {
        val day get() = due.take(10).takeIf { it.matches(Regex("""\d{4}-\d{2}-\d{2}""")) }
        val min get() = if (day != null && due.length >= 16) Logic.minute(due.substring(11, 16)) else null
    }

    private fun arr(c: Context) = try { JSONArray(Prefs.tasks(c)) } catch (_: Exception) { JSONArray() }

    fun all(c: Context): List<T> { val a = arr(c); return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
        .map { T(it.optString("task"), it.optString("due").trim(), it.optString("status") == "done") }.filter { it.text.isNotBlank() } }
    fun open(c: Context) = all(c).filter { !it.done }

    @Synchronized private fun edit(c: Context, text: String, f: (JSONObject) -> Unit): Boolean {
        val a = arr(c)
        val o = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.firstOrNull { it.optString("task") == text } ?: return false
        f(o); Prefs.setTasks(c, a.toString()); return true
    }

    fun setDone(c: Context, text: String, done: Boolean) = edit(c, text) { it.put("status", if (done) "done" else "open") }

    /** Pushing something to a later day is counted: after two times "tomorrow" is no longer offered. */
    fun setDue(c: Context, text: String, due: String): Boolean = edit(c, text) { o ->
        val old = o.optString("due").take(10)
        o.put("due", due).put("status", "open")
        if (old.length == 10 && due.take(10) > old) countMove(c, text)
    }

    @Synchronized fun remove(c: Context, text: String) {
        val a = arr(c); val out = JSONArray()
        for (i in 0 until a.length()) { val o = a.optJSONObject(i) ?: continue; if (o.optString("task") != text) out.put(o) }
        Prefs.setTasks(c, out.toString())
    }

    @Synchronized fun add(c: Context, text: String, due: String) {
        val a = arr(c); a.put(JSONObject().put("task", text.take(120)).put("due", due).put("status", "open")); Prefs.setTasks(c, a.toString())
    }

    private fun moveMap(c: Context) = try { JSONObject(Prefs.moves(c)) } catch (_: Exception) { JSONObject() }
    fun moves(c: Context, text: String) = moveMap(c).optInt(text.lowercase().take(80), 0)
    private fun countMove(c: Context, text: String) {
        val m = moveMap(c)
        if (m.length() > 60) m.keys().asSequence().toList().take(20).forEach { m.remove(it) }
        Prefs.setMoves(c, m.put(text.lowercase().take(80), moves(c, text) + 1).toString())
    }
}

/** Exact answers from his own schedule. No AI, no internet. */
object Answers {
    private fun nowMin() = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
    private fun minuteOf(t: Long) = Calendar.getInstance().apply { timeInMillis = t }.let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
    private fun dur(m: Int) = if (m >= 60) "${m / 60} h" + (if (m % 60 > 0) " ${m % 60} min" else "") else "$m min"
    private fun clean(s: String) = s.removePrefix("📅 ").trim()
    fun day(offset: Int): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, offset) }.time)
    fun dayName(offset: Int): String = when (offset) { 0 -> "Today"; 1 -> "Tomorrow"
        else -> SimpleDateFormat("EEEE", Locale.US).format(Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, offset) }.time) }

    /** Fixed events, today's plan blocks and timed tasks of one day: (start, end or null, what, fixed). */
    private class Item(val start: Int, val end: Int?, val what: String, val fixed: Boolean)

    private fun items(c: Context, offset: Int): List<Item> {
        val out = mutableListOf<Item>()
        Schedule.blocks(c, offset).filter { it.end > it.start }.forEach { out.add(Item(minuteOf(it.start), minuteOf(it.end).let { e -> if (e == 0) 1440 else e }, clean(it.title), true)) }
        if (offset == 0 && Watchdog.planFresh(c)) Watchdog.todayBlocks(c).filter { !Watchdog.NOT_WATCHED.containsMatchIn(it.third) }
            .forEach { b -> if (out.none { it.start == b.first }) out.add(Item(b.first, b.second, b.third, false)) }
        val d = day(offset)
        Tasks.open(c).filter { it.day == d && it.min != null }.forEach { t -> if (out.none { it.start == t.min }) out.add(Item(t.min!!, null, t.text, false)) }
        return out.sortedBy { it.start }
    }

    /** Big line on the sheet. */
    fun headline(c: Context): String {
        val m = nowMin(); val l = items(c, 0)
        l.firstOrNull { it.fixed && m >= it.start && m < (it.end ?: it.start) }?.let { return "Busy until ${Logic.hm(it.end!!)}" }
        l.firstOrNull { it.start > m && (it.fixed || it.end != null) }?.let { return "Free until ${Logic.hm(it.start)}" }
        val lo = Logic.minute(Prefs.lightsOut(c)) ?: 1410
        return if (m < lo) "Free until ${Prefs.lightsOut(c)}" else "It's late. Bed."
    }

    fun now(c: Context): String {
        val m = nowMin(); val l = items(c, 0)
        l.firstOrNull { it.end != null && m >= it.start && m < it.end }?.let { return "${it.what}, until ${Logic.hm(it.end!!)}. ${dur(it.end - m).replaceFirstChar { ch -> ch.uppercase() }} left." }
        l.firstOrNull { it.start > m }?.let { return "Nothing until ${Logic.hm(it.start)}. Then: ${it.what}, in ${dur(it.start - m)}." }
        val d = day(0)
        Tasks.open(c).firstOrNull { it.day != null && it.day!! <= d && (it.min == null || it.day!! < d) }?.let { return "No fixed time, but this is still open: ${it.text}." }
        return "Nothing left today."
    }

    fun forDay(c: Context, offset: Int): String {
        val l = items(c, offset).filter { offset > 0 || (it.end ?: it.start) > nowMin() }
        val any = Tasks.open(c).filter { it.day == day(offset) && it.min == null }.map { it.text }
        val wake = if (offset == 1 && Prefs.wakeEnabled(c) && !Calls.blocked(c, true)) "Up at %02d:%02d. ".format(Locale.US, Prefs.wakeHour(c), Prefs.wakeMin(c)) else ""
        val body = l.take(5).joinToString(", ") { "${Logic.hm(it.start)} ${it.what.take(50)}" }
        return "${dayName(offset)}: $wake" + (body.ifBlank { if (any.isEmpty()) "nothing planned" else "no fixed times" }) + "." +
            (if (l.size > 5) " And ${l.size - 5} more." else "") + (if (any.isNotEmpty()) " Any time: ${any.take(3).joinToString(", ") { it.take(50) }}." else "")
    }

    fun free(c: Context, offset: Int, minute: Int?): String {
        val name = dayName(offset)
        if (minute == null) {
            val s = Schedule.freeSlots(c, offset).joinToString(", ") { "${Logic.hm(minuteOf(it.first))}–${Logic.hm(minuteOf(it.second))}" }
            return if (s.isBlank()) "$name: no free time." else "$name you're free $s."
        }
        val l = items(c, offset)
        l.firstOrNull { it.end != null && minute >= it.start && minute < it.end }?.let {
            return if (it.fixed) "No. ${it.what} is on until ${Logic.hm(it.end!!)}." else "Nothing fixed, but you planned ${it.what} until ${Logic.hm(it.end!!)}." }
        val next = l.firstOrNull { it.start > minute }
        return if (next == null) "Yes, and nothing after it." else "Yes, until ${Logic.hm(next.start)} (${next.what.take(50)})."
    }
}

/** Builds the cards for the review and writes the answers straight to the phone. */
object Review {
    private const val MAX = 8
    fun today() = Answers.day(0)

    private fun whenText(due: String): String {
        val d = due.take(10); val t = due.drop(11).take(5)
        val name = when (d) { Answers.day(0) -> "today"; Answers.day(1) -> "tomorrow"; Answers.day(-1) -> "yesterday"
            else -> try { SimpleDateFormat("EEE d MMM", Locale.US).format(SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(d)!!) } catch (_: Exception) { d } }
        return if (t.length == 5) "$name $t" else name
    }

    fun cards(c: Context): List<ReviewFlow.Card> {
        val today = today(); val cal = Calendar.getInstance(); val m = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val open = Tasks.open(c)
        fun card(k: ReviewFlow.Kind, t: Tasks.T) = ReviewFlow.Card(k, t.text, t.due, whenText(t.due), Tasks.moves(c, t.text))
        val did = open.filter { t -> t.day != null && (t.day!! < today || (t.day == today && (t.min?.let { it <= m } ?: (m >= 17 * 60)))) }
            .sortedBy { it.due }.map { card(ReviewFlow.Kind.DID, it) }.toMutableList()
        // No to-dos for today: go over the work blocks of the plan instead.
        if (did.isEmpty() && Tasks.all(c).none { it.day == today } && Watchdog.planFresh(c))
            Watchdog.todayBlocks(c).filter { it.second <= m && !Watchdog.NOT_WATCHED.containsMatchIn(it.third) }.take(4)
                .forEach { did.add(ReviewFlow.Card(ReviewFlow.Kind.DID, it.third.take(80), "$today ${Logic.hm(it.first)}", "today ${Logic.hm(it.first)}")) }
        val plan = open.filter { it.day == Answers.day(1) }.sortedBy { it.due }.take(2).map { card(ReviewFlow.Kind.PLAN, it) }
        val ask = Mind.openQuestion(c)?.let { listOf(ReviewFlow.Card(ReviewFlow.Kind.ASK, it.second, "", "")) } ?: emptyList()
        return did.takeLast(MAX - 1 - minOf(plan.size, 1)) + plan + ask
    }

    fun count(c: Context) = cards(c).size

    fun flow(c: Context): ReviewFlow {
        val cal = Calendar.getInstance()
        return ReviewFlow(cards(c), today(), Answers.day(1), cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE))
    }

    /** Saves one answer. Returns the state before it, for undo. */
    fun apply(c: Context, o: ReviewFlow.Outcome): Pair<String, String> {
        val before = Prefs.tasks(c) to Prefs.moves(c)
        val t = o.card.label
        when (o.what) {
            "done" -> Tasks.setDone(c, t, true)
            "moved" -> if (!Tasks.setDue(c, t, o.due)) Tasks.add(c, t, o.due)
            "dropped" -> Tasks.remove(c, t)
            "answered" -> { Mind.openQuestion(c)?.let { Mind.markAsked(c, it.first) }; Prefs.addLater(c, "He answered the question \"${o.card.label}\": ${o.note}") }
        }
        return before
    }

    fun undo(c: Context, before: Pair<String, String>) { Prefs.setTasks(c, before.first); Prefs.setMoves(c, before.second) }

    /** After the last card (or when he closes it halfway). spoken = what was said, "" when he only tapped. */
    fun finish(c: Context, f: ReviewFlow, spoken: String) {
        if (f.log.isEmpty()) return
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (f.finished) { if (hour >= 17 || hour < 4) Prefs.setReviewedDay(c, today()); Prefs.setLastCallEnd(c); Nudge.answered(c) }
        val kept = f.log.count { it.what == "done" }; val missed = f.log.filter { it.missed }
        Prefs.addPromises(c, kept, missed.size)
        missed.take(5).forEach { Mind.slip(c, "plan not kept") }
        val lines = f.log.joinToString("; ") { "${it.card.label.take(50)}: ${it.what}${if (it.due.isNotBlank()) " to ${it.due}" else ""}${if (it.note.isNotBlank()) " (${it.note.take(80)})" else ""}" }
        Prefs.addNote(c, SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()) + ": Review on the screen. $lines")
        val app = c.applicationContext
        Thread {
            Mind.check(app)
            // Only a spoken review needs Claude to read it; taps are already exact and cost nothing.
            if (spoken.isNotBlank() && Prefs.apiKey(app).isNotBlank())
                Manager.review(app, Scheduler.MODE_FACE, spoken + "\n[ALREADY SAVED by the app, exact: $lines]")
            Talk.flush(app)
            NotionSync.syncAsync(app)
        }.start()
    }
}
