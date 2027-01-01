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

    /** First line = what counts now (the voice reads only that). Finished committees are listed below it, for the record. */
    fun absencesText(c: Context): String {
        val now = System.currentTimeMillis()
        val exams = Schedule.examEnds(c)
        val stored = Prefs.closedCommittees(c)
        val all = Prefs.absences(c).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.filter { it.optDouble("hours", 0.0) != 0.0 }
        val (open, closed) = all.partition { o ->
            val k = o.optString("committee")
            Logic.absenceCounts(o.optLong("t"), listOfNotNull(stored[k.uppercase()], Logic.committeeEnded(k, now, exams)).maxOrNull(), Logic.committeeRunning(k, now, exams))
        }
        fun sums(l: List<JSONObject>) = l.groupBy { it.optString("committee") }.mapValues { e -> e.value.sumOf { it.optDouble("hours", 0.0) } }
        val first = if (open.isEmpty()) "(none recorded)" else sums(open).entries.joinToString("; ") { e ->
            val lim = Prefs.absenceLimit(c, e.key)
            if (lim == null) "${e.key}: ${"%.1f".format(e.value)} h (limit unknown — ask him)"
            else "${e.key}: ${"%.1f".format(e.value)} of ${"%.0f".format(lim)} h used, ${"%.1f".format(lim - e.value)} h left"
        }
        return first + open.joinToString("") { o -> "\n- ${fmt.format(Date(o.optLong("t")))} ${o.optString("committee")} ${o.optDouble("hours")} h${o.optString("note").takeIf { n -> n.isNotBlank() }?.let { n -> ": $n" } ?: ""}" } +
            sums(closed).entries.joinToString("") { "\nFinished: ${it.key}, final count ${"%.1f".format(it.value)} h. Doesn't count any more." }
    }

    fun build(c: Context, sinceLast: Boolean = true, maxCalls: Int = 15): String {
        val since = if (sinceLast) Prefs.lastExport(c) else 0L
        val sb = StringBuilder()
        sb.append("WAKECALL REPORT — ${fmt.format(Date())}\n")
        sb.append("(Reply with a $MARK block if you want to change my list, tasks, plan or calls.)\n\n")

        sb.append("CURRENT TRUTH (the voice and the manager read exactly this)\n").append(Mind.truth(c)).append("\n\n")
        sb.append("SELF-CHECK: ${Prefs.checkStatus(c)} · calls compared with saved data: ${Prefs.mindDay(c).ifBlank { "never" }}\n")
        sb.append("Open points (key | problem):\n").append(Mind.issues(c).joinToString("\n") { "- ${it.key} | ${it.text}" }.ifBlank { "(none)" }).append("\n")
        sb.append("Fixed by herself:\n").append(Prefs.fixes(c).ifBlank { "(nothing)" }).append("\n\n")
        sb.append("ATHENA'S OWN REVIEW\n").append(Prefs.selfReview(c).ifBlank { "(first one on Sunday)" }).append("\n")
        sb.append("Slips: ").append(Mind.slipsText(c)).append("\nLessons:\n").append(Mind.lessonsReport(c)).append("\n\n")
        sb.append("RESPONSIBILITIES\n")
        Prefs.respList(c).forEachIndexed { i, r -> sb.append("${i + 1}. $r\n") }

        sb.append("\nSCHEDULE\n").append(Schedule.context(c)).append("\n")
        sb.append("\nABSENCES\n").append(absencesText(c)).append("\n")
        sb.append("\nSETTINGS\n").append(settingsSummary(c)).append("\n")
        sb.append("What can ring now: ${Calls.canRing(c).joinToString("; ").ifBlank { "nothing" }}\n")
        sb.append("Offline: ${WakeLines.recorded(c)}/${Logic.WAKE_LINES.size} wake-up lines recorded; Gemma ${if (LocalBrain.installed(c)) "installed" else "not installed"}; ${Prefs.later(c).length()} message(s) waiting for internet\n")
        sb.append("\nGOALS\n").append(Study.goalsText(c)).append("\n")
        sb.append("\nMASTER PLAN (from Claude chat)\n").append(Prefs.masterPlan(c).ifBlank { "(none yet)" }).append("\n")
        sb.append("\nSTUDY\n").append(Study.summary(c)).append("\nNext:\n").append(Study.nextText(c, 6)).append("\n")
        sb.append("Ledger:\n").append(Study.ledgerText(c).ifBlank { "(no lectures)" }).append("\n")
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

        sb.append("\nMANAGER REVIEW STATUS: ${Prefs.lastReview(c)}\n")
        sb.append("PRESSURE: ${Brain.pressureText(c)}\n")
        sb.append("DAY PLAN STATUS: ${Prefs.planStatus(c)}\n")
        sb.append("\nPHONE TODAY\n").append(Watchdog.todayText(c)).append("\n")
        Prefs.weekReport(c).takeIf { it.isNotBlank() }?.let { sb.append("\nWEEKLY REPORT (${it.lines().first()})\n${it.lines().drop(1).joinToString("\n")}\n") }
        sb.append("\nPROFILE (what Athena knows about him)\n").append(Prefs.profile(c).ifBlank { "(not written yet)" }).append("\n")
        sb.append("\nNOTES FROM CALLS\n").append(Prefs.notes(c).ifBlank { "(none)" }).append("\n")

        val chat = Prefs.mgrChat(c)
        sb.append("\nMANAGER CHAT (RECENT)\n")
        if (chat.length() == 0) sb.append("(none)\n")
        for (i in maxOf(0, chat.length() - 10) until chat.length()) {
            val o = chat.getJSONObject(i)
            if (o.optBoolean("p")) continue // personal check-ins stay on the phone
            sb.append(if (o.optString("r") == "user") "Alef: " else "Manager: ").append(o.optString("t").replace("\n", " ").take(300)).append("\n")
        }

        val callLog = Prefs.callLog(c)
        val recent = (0 until callLog.length()).map { callLog.getJSONObject(it) }.filter { it.optLong("t") > since }.takeLast(maxCalls)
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
        json.optJSONArray("goals")?.let { parts.add("Goals: ${it.length()}") }
        if (json.has("master_plan")) parts.add("Master plan: updated")
        json.optJSONArray("lectures")?.let { parts.add("Lectures: ${it.length()} status change(s)") }
        if (json.has("study_min")) parts.add("Study pace: ${json.optInt("study_min")} min/lecture")
        if (json.has("plan")) parts.add("Plan: updated")
        json.optJSONArray("calls")?.let { parts.add("Planned calls: ${it.length()} (replaces the queue)") }
        json.optJSONArray("add_calls")?.let { parts.add("New call${if (it.length() > 1) "s" else ""}: ${it.length()}") }
        json.optJSONObject("wake_daily")?.let {
            parts.add(if (it.optBoolean("on", true)) "Daily wake-up: ${it.optString("time")}" else "Daily wake-up: off")
        }
        json.optJSONObject("settings")?.let { st -> settingsLines(st).forEach { parts.add(it) } }
        json.optJSONArray("schedule_add")?.let { parts.add("Schedule: +${it.length()} event(s)") }
        json.optJSONArray("schedule_remove")?.let { parts.add("Schedule: remove ${it.length()} match(es)") }
        json.optJSONArray("calendar_ignore")?.let { parts.add("Calendar: ignore ${it.length()} kind(s) of event") }
        json.optJSONArray("weekly_add")?.let { parts.add("Weekly: +${it.length()} block(s)") }
        json.optJSONArray("weekly_remove")?.let { parts.add("Weekly: remove ${it.length()}") }
        json.optJSONObject("absence")?.let { parts.add("Absence: ${it.optString("committee")} +${it.optDouble("hours")} h") }
        json.optJSONObject("absence_set")?.let { parts.add("Absences ${it.optString("committee")}: ${it.optDouble("hours")} h total") }
        json.optJSONObject("absence_limit")?.let { parts.add("Absence limit ${it.optString("committee")}: ${it.optDouble("hours")} h") }
        if (json.has("quiet_until")) parts.add(json.optString("quiet_until").let { if (it.isBlank()) "Quiet time: off" else "No calls until $it" })
        json.optJSONArray("drop_notes")?.let { parts.add("Remove ${it.length()} note(s)") }
        if (json.optString("ask").isNotBlank()) parts.add("Question for him: 1")
        json.optJSONArray("resolve")?.let { parts.add("Settled: ${it.length()} open point(s)") }
        if (parts.isEmpty()) return null
        return Parsed(json, parts.joinToString("\n"))
    }

    /** Settings / daily wake-up changes need his explicit permission. */
    fun needsPermission(p: Parsed) = p.json.has("settings") || p.json.has("wake_daily")

    fun withoutSettings(p: Parsed): Parsed? {
        val j = JSONObject(p.json.toString()); j.remove("settings"); j.remove("wake_daily")
        return parse(MARK + j.toString())
    }

    private val TONES = listOf("soft", "balanced", "strict")
    private val LANGS = mapOf("en" to "en-US", "tr" to "tr-TR", "fa" to "fa-IR")

    private fun settingsLines(st: JSONObject): List<String> {
        val out = mutableListOf<String>()
        if (st.has("calls_off")) out.add(when (st.optString("calls_off")) {
            "all" -> "Stop ALL calls, wake-ups too"; "keep_wake" -> "Stop all calls except wake-ups"; else -> "Turn calls back on" })
        if (st.has("wake_on")) out.add("Daily wake-up: " + if (st.optBoolean("wake_on")) "on" else "off")
        if (st.has("wake_time")) out.add("Wake-up time: ${st.optString("wake_time")}")
        if (st.has("planned_on")) out.add("Calls planned by Claude: " + if (st.optBoolean("planned_on")) "on" else "off")
        if (st.has("random_on")) out.add("Random check-ins: " + if (st.optBoolean("random_on")) "on" else "off")
        if (st.has("random_per_day")) out.add("Random check-ins per day: ${st.optInt("random_per_day")}")
        if (st.has("hours")) out.add("Allowed hours: ${st.optString("hours")}")
        if (st.has("voice")) out.add("Live call voice: ${st.optString("voice")}")
        if (st.has("lang")) out.add("Language: ${st.optString("lang")}")
        if (st.has("tone")) out.add("Tone: ${st.optString("tone")}")
        if (st.has("interrupt")) out.add("Interrupt by talking: " + if (st.optBoolean("interrupt")) "on" else "off")
        if (st.has("review_on")) out.add("Evening review: " + if (st.optBoolean("review_on")) "on" else "off")
        if (st.has("review_time")) out.add("Evening review time: ${st.optString("review_time")}")
        if (st.has("week_plan_on")) out.add("Sunday week planning: " + if (st.optBoolean("week_plan_on")) "on" else "off")
        if (st.has("week_plan_time")) out.add("Week planning time (Sun): ${st.optString("week_plan_time")}")
        return out
    }

    private fun applySettings(c: Context, st: JSONObject) {
        val time = Regex("(\\d{1,2}):(\\d{2})")
        if (st.has("calls_off")) Calls.setStop(c, when (st.optString("calls_off")) { "all" -> Calls.OFF; "keep_wake" -> Calls.ONLY_WAKE; else -> Calls.ON })
        if (st.has("wake_on")) { Prefs.setWakeEnabled(c, st.optBoolean("wake_on")); Scheduler.cancelSnooze(c) }
        time.find(st.optString("wake_time"))?.let { m ->
            Prefs.setWakeTime(c, m.groupValues[1].toInt().coerceIn(0, 23), m.groupValues[2].toInt().coerceIn(0, 59))
        }
        if (st.has("planned_on")) Prefs.setPlannedEnabled(c, st.optBoolean("planned_on"))
        if (st.has("random_on")) Prefs.setCheckEnabled(c, st.optBoolean("random_on"))
        val hrs = Regex("(\\d{1,2})\\D+(\\d{1,2})").find(st.optString("hours"))
        if (hrs != null || st.has("random_per_day")) {
            Prefs.setCheckWindow(c,
                hrs?.groupValues?.get(1)?.toInt() ?: Prefs.checkStart(c),
                hrs?.groupValues?.get(2)?.toInt() ?: Prefs.checkEnd(c),
                if (st.has("random_per_day")) st.optInt("random_per_day") else Prefs.checksPerDay(c))
        }
        st.optString("voice").takeIf { it.isNotBlank() }?.let { v ->
            GeminiTts.VOICES.firstOrNull { it.equals(v, ignoreCase = true) }?.let { Prefs.setGeminiVoice(c, it) }
        }
        st.optString("lang").takeIf { it.isNotBlank() }?.let { l ->
            LANGS[l.take(2).lowercase()]?.let { Prefs.setLang(c, it) }
        }
        st.optString("tone").takeIf { it.isNotBlank() }?.let { t ->
            TONES.indexOf(t.lowercase()).takeIf { it >= 0 }?.let { Prefs.setTone(c, it) }
        }
        if (st.has("interrupt")) Prefs.setVoiceInterrupt(c, st.optBoolean("interrupt"))
        st.optString("personality").takeIf { it.isNotBlank() }?.let { p ->
            Prefs.setPersona(c, if (p.lowercase().startsWith("strat")) 1 else 0)
        }
        time.find(st.optString("lights_out"))?.let { m -> Prefs.setLightsOut(c, "%02d:%02d".format(m.groupValues[1].toInt(), m.groupValues[2].toInt())) }
        if (st.has("watch_on")) Prefs.setWatchOn(c, st.optBoolean("watch_on"))
        if (st.has("night_watch_on")) Prefs.setNightWatchOn(c, st.optBoolean("night_watch_on"))
        if (st.has("review_on")) Prefs.setReviewOn(c, st.optBoolean("review_on"))
        time.find(st.optString("review_time"))?.let { m -> Prefs.setReviewTime(c, "%02d:%02d".format(m.groupValues[1].toInt().coerceIn(0, 23), m.groupValues[2].toInt().coerceIn(0, 59))) }
        if (st.has("week_plan_on")) Prefs.setWeekPlanOn(c, st.optBoolean("week_plan_on"))
        time.find(st.optString("week_plan_time"))?.let { m -> Prefs.setWeekPlanTime(c, "%02d:%02d".format(m.groupValues[1].toInt().coerceIn(0, 23), m.groupValues[2].toInt().coerceIn(0, 59))) }
        Scheduler.rescheduleAll(c)
    }

    /** One line describing all current settings, for the manager. */
    fun settingsSummary(c: Context): String =
        (if (Prefs.callStop(c) == Calls.ON) "" else "CALLS STOPPED BY HIM (${Calls.label(c)}); ") +
        "daily wake-up ${if (Prefs.wakeEnabled(c)) "on %02d:%02d".format(Prefs.wakeHour(c), Prefs.wakeMin(c)) else "off"}; " +
        "planned calls ${if (Prefs.plannedEnabled(c)) "on" else "off"}; " +
        "random check-ins ${if (Prefs.checkEnabled(c)) "on (${Prefs.checksPerDay(c)}/day)" else "off"}; " +
        "allowed hours ${Prefs.checkStart(c)}-${Prefs.checkEnd(c)}; voice ${Prefs.geminiVoice(c)}; " +
        "language ${Prefs.lang(c)}; tone ${TONES[Prefs.tone(c)]}; interrupt by talking ${if (Prefs.voiceInterrupt(c)) "on" else "off"}; " +
        "ROUTINE CALLS (settings, not in PLANNED CALLS): evening review ${if (Prefs.reviewOn(c)) "daily " + Prefs.reviewTime(c) + " (skipped on Sundays — the week planning call covers it)" else "off"}, " +
        "week planning ${if (Prefs.weekPlanOn(c)) "Sun " + Prefs.weekPlanTime(c) else "off"}; routines don't ring if a call happened in the last 45 min or one is due within 30 min" +
        (if (Prefs.quietUntil(c) > System.currentTimeMillis())
            "; QUIET (no check-ins/planned calls) until " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(Prefs.quietUntil(c))) else "")

    /** "Wake-up moved to 12:30" must not ring at 08:08. Never moved past the first fixed thing of that day. */
    private fun wakeAt(c: Context, why: String, at: Long, now: Long): Long {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = at }
        val fix = Logic.wakeTimeFix(why, cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)) ?: return at
        cal.set(java.util.Calendar.HOUR_OF_DAY, fix / 60); cal.set(java.util.Calendar.MINUTE, fix % 60); cal.set(java.util.Calendar.SECOND, 0)
        val t = cal.timeInMillis
        if (t < now) return at
        if (t > at && (0..3).any { d -> Schedule.blocks(c, d).any { it.end > it.start && it.start in at..t } }) return at
        Prefs.addFixes(c, listOf(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).let { f -> f.format(Date(now)) + " moved a wake-up from " + f.format(Date(at)) + " to " + f.format(Date(t)) + " (the time he asked for)" }))
        return t
    }

    /** Calls given as {"in_min": n} or {"at": "yyyy-MM-dd HH:mm"}; "asked": true marks a call he requested. */
    private fun readCalls(c: Context, a: JSONArray, now: Long): List<Pair<Long, String>> {
        val parser = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            // A clock time beats "minutes from now", which the manager can miscount.
            var at = (try { parser.parse(o.optString("at"))?.time } catch (_: Exception) { null })
                ?: if (o.has("in_min")) now + (o.optDouble("in_min", 0.0).coerceAtLeast(0.5) * 60_000).toLong() else return@mapNotNull null
            if (at < now) return@mapNotNull null
            var why = o.optString("why").take(80)
            if (o.optString("type") == "wake" && !Logic.isWake(why)) why = "Wake-up: $why"
            if (!o.optBoolean("chat")) at = wakeAt(c, why, at, now)
            if (o.optBoolean("asked") && !why.startsWith(ASKED)) why = ASKED + why
            // Calls from Claude chat: the in-app planner may not drop them.
            else if (o.optBoolean("chat") && !isProtected(why)) why = AUTO + why
            at to why
        }
    }

    const val ASKED = "You asked: "
    const val AUTO = "Auto: "
    fun isProtected(why: String) = why.startsWith(ASKED) || why.startsWith(AUTO)

    /** "" or a past time ends quiet time. */
    fun setQuiet(c: Context, at: String) {
        val t = try { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).parse(at)?.time } catch (_: Exception) { null } ?: 0L
        Prefs.setQuietUntil(c, t)
    }

    fun apply(c: Context, p: Parsed) {
        val j = p.json
        val t = System.currentTimeMillis()
        j.optJSONObject("settings")?.let { applySettings(c, it) }
        if (j.has("quiet_until")) setQuiet(c, j.optString("quiet_until"))
        fun strs(k: String) = j.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optString(it) } }
        strs("schedule_remove")?.let { Schedule.removeDated(c, it) }
        strs("calendar_ignore")?.let { Prefs.addCalIgnore(c, it) }
        j.optJSONArray("goals")?.let { Prefs.setGoals(c, it) }
        if (j.has("master_plan")) Prefs.setMasterPlan(c, j.optString("master_plan"))
        strs("schedule_add")?.let { Schedule.addDated(c, it) }
        strs("weekly_remove")?.let { Schedule.removeWeekly(c, it) }
        strs("weekly_add")?.let { Schedule.addWeekly(c, it) }
        Study.applyFrom(c, j)   // after the timetable changes, so new lectures can be marked
        j.optJSONObject("absence_limit")?.let { o ->
            if (o.optDouble("hours", 0.0) > 0) Prefs.setAbsenceLimit(c, o.optString("committee", "?"), o.optDouble("hours"))
        }
        j.optJSONObject("absence_set")?.let { o ->
            Prefs.setAbsenceTotal(c, o.optString("committee", "?"), o.optDouble("hours", 0.0), o.optString("note"))
        }
        j.optJSONObject("absence")?.let { o ->
            val h = o.optDouble("hours", 0.0)
            if (h != 0.0) Prefs.addAbsence(c, o.optString("committee", "?"), h, o.optString("note"))
        }
        j.optJSONArray("drop_notes")?.let { a -> Prefs.dropNotes(c, (0 until a.length()).map { a.optInt(it) }) }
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
                out.put(JSONObject().put("task", listOf("t", "task", "title", "name", "text").map { k -> o.optString(k) }.firstOrNull { it.isNotBlank() } ?: "")
                    .put("due", o.optString("due"))
                    .put("status", if (o.optBoolean("done")) "done" else "open"))
            }
            Prefs.setTasks(c, out.toString())
        }
        if (j.has("plan")) Prefs.setPlan(c, j.optString("plan"))
        j.optJSONArray("calls")?.let { a ->
            Prefs.setPlannedCalls(c, readCalls(c, a, t))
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
            Prefs.setPlannedCalls(c, Prefs.plannedCalls(c) + readCalls(c, a, t))
            Scheduler.schedulePlanned(c)
        }
        j.optString("ask").takeIf { it.isNotBlank() }?.let { Prefs.setChatQuestion(c, it) }
        strs("resolve")?.let { Prefs.addResolved(c, it) }
        Mind.check(c)
    }
}
