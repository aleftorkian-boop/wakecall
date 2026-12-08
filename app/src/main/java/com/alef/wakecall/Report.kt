package com.alef.wakecall

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bridge to Claude in the chat app: export a full report to share there,
 * and import an update block Claude writes back.
 */
object Report {
    const val MARK = "WAKECALL-UPDATE"
    private val fmt get() = SimpleDateFormat("EEE d MMM, HH:mm", Locale.US)

    fun build(c: Context, sinceLast: Boolean = true): String {
        val since = if (sinceLast) Prefs.lastExport(c) else 0L
        val sb = StringBuilder()
        sb.append("WAKECALL REPORT — ${fmt.format(Date())}\n")
        sb.append("(Reply with a $MARK block if you want to change my list, tasks, plan or calls.)\n\n")

        sb.append("RESPONSIBILITIES\n")
        Prefs.respList(c).forEachIndexed { i, r -> sb.append("${i + 1}. $r\n") }

        sb.append("\nTASKS\n").append(Manager.tasksText(c).ifBlank { "(none)" }).append("\n")
        sb.append("\nPLAN\n").append(Prefs.plan(c).ifBlank { "(none)" }).append("\n")

        sb.append("\nPLANNED CALLS\n")
        val calls = Prefs.plannedCalls(c)
        if (calls.isEmpty()) sb.append("(none)\n") else calls.forEach { sb.append("- ${fmt.format(Date(it.first))}: ${it.second}\n") }

        val log = Prefs.changes(c)
        if (log.length() > 0) {
            sb.append("\nCHANGES CLAUDE (IN-APP) MADE\n")
            for (i in maxOf(0, log.length() - 10) until log.length()) {
                val o = log.getJSONObject(i)
                val when_ = fmt.format(Date(o.optLong("t")))
                val what = when (o.optString("k")) {
                    "add" -> "added: ${o.optString("a")}"
                    "remove" -> "removed: ${o.optString("a")}"
                    else -> "edited: ${o.optString("a")} → ${o.optString("b")}"
                }
                sb.append("- $when_ $what${if (o.optBoolean("undone")) " (UNDONE by me)" else ""}\n")
            }
        }

        sb.append("\nNOTES FROM CALLS\n").append(Prefs.notes(c).ifBlank { "(none)" }).append("\n")

        val callLog = Prefs.callLog(c)
        val recent = (0 until callLog.length()).map { callLog.getJSONObject(it) }.filter { it.optLong("t") > since }
        sb.append("\nCALL TRANSCRIPTS ${if (sinceLast && since > 0) "SINCE LAST REPORT" else "(RECENT)"}\n")
        if (recent.isEmpty()) sb.append("(none)\n")
        recent.forEach {
            sb.append("\n— ${fmt.format(Date(it.optLong("t")))} · ${it.optString("mode")}\n${it.optString("text")}\n")
        }
        return sb.toString()
    }

    class Parsed(val json: JSONObject, val summary: String)

    /** Find and parse a WAKECALL-UPDATE block in pasted text. */
    fun parse(text: String): Parsed? {
        val at = text.indexOf(MARK)
        if (at < 0) return null
        val start = text.indexOf('{', at)
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = try { JSONObject(text.substring(start, end + 1)) } catch (_: Exception) { return null }
        val parts = mutableListOf<String>()
        json.optJSONArray("responsibilities")?.let { parts.add("Responsibilities: ${it.length()} items (replaces the list)") }
        json.optJSONArray("tasks")?.let { parts.add("Tasks: ${it.length()} (replaces the list)") }
        if (json.has("plan")) parts.add("Plan: updated")
        json.optJSONArray("calls")?.let { parts.add("Planned calls: ${it.length()} (replaces the queue)") }
        json.optJSONArray("add_calls")?.let { parts.add("New call${if (it.length() > 1) "s" else ""}: ${it.length()}") }
        json.optJSONObject("wake_daily")?.let {
            parts.add(if (it.optBoolean("on", true)) "Daily wake-up: ${it.optString("time")}" else "Daily wake-up: off")
        }
        if (parts.isEmpty()) return null
        return Parsed(json, parts.joinToString("\n"))
    }

    /** Calls given as {"in_min": n} or {"at": "yyyy-MM-dd HH:mm"}; "asked": true marks a call he requested. */
    private fun readCalls(a: JSONArray, now: Long): List<Pair<Long, String>> {
        val parser = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val at = if (o.has("in_min")) now + (o.optDouble("in_min", 0.0).coerceAtLeast(0.5) * 60_000).toLong()
                else (try { parser.parse(o.optString("at"))?.time } catch (_: Exception) { null } ?: return@mapNotNull null)
            if (at < now) return@mapNotNull null
            var why = o.optString("why").take(80)
            if (o.optString("type") == "wake" && !why.contains("wake", ignoreCase = true)) why = "Wake-up: $why"
            if (o.optBoolean("asked") && !why.startsWith(ASKED)) why = ASKED + why
            at to why
        }
    }

    const val ASKED = "You asked: "

    fun apply(c: Context, p: Parsed) {
        val j = p.json
        val t = System.currentTimeMillis()
        j.optJSONArray("responsibilities")?.let { a ->
            val old = Prefs.respList(c)
            val new = (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotBlank() }
            val log = Prefs.changes(c)
            old.filter { it !in new }.forEach { log.put(JSONObject().put("t", t).put("k", "remove").put("a", it).put("by", "chat")) }
            new.filter { it !in old }.forEach { log.put(JSONObject().put("t", t).put("k", "add").put("a", it).put("by", "chat")) }
            Prefs.setResp(c, new)
            Prefs.setChanges(c, log)
        }
        j.optJSONArray("tasks")?.let { a ->
            val out = JSONArray()
            for (i in 0 until minOf(a.length(), 15)) {
                val o = a.optJSONObject(i) ?: continue
                out.put(JSONObject().put("task", o.optString("t", o.optString("task")))
                    .put("due", o.optString("due"))
                    .put("status", if (o.optBoolean("done")) "done" else "open"))
            }
            Prefs.setTasks(c, out.toString())
        }
        if (j.has("plan")) Prefs.setPlan(c, j.optString("plan"))
        j.optJSONArray("calls")?.let { a ->
            Prefs.setPlannedCalls(c, readCalls(a, t))
            Scheduler.schedulePlanned(c)
        }
        j.optJSONObject("wake_daily")?.let { w ->
            val on = w.optBoolean("on", true)
            Prefs.setWakeEnabled(c, on)
            Regex("(\\d{1,2}):(\\d{2})").find(w.optString("time"))?.let { m ->
                Prefs.setWakeTime(c, m.groupValues[1].toInt().coerceIn(0, 23), m.groupValues[2].toInt().coerceIn(0, 59))
            }
            Scheduler.scheduleWake(c)
        }
        j.optJSONArray("add_calls")?.let { a ->
            Prefs.setPlannedCalls(c, Prefs.plannedCalls(c) + readCalls(a, t))
            Scheduler.schedulePlanned(c)
        }
    }
}
