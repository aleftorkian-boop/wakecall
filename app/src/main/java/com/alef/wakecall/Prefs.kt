package com.alef.wakecall

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("wakecall", Context.MODE_PRIVATE)

    const val DEFAULT_CONTEXT =
        "3rd-year medical student at Atılım University, Ankara.\n" +
        "Works at Ebrişem Gallery on Saturdays and Sundays (runs their Instagram).\n" +
        "MED321 research project with Yasamin (Prader-Willi / Angelman, genomic imprinting).\n" +
        "Coaching his boss for a PhD exam.\n" +
        "Music project: Hamasé."

    fun apiKey(c: Context) = p(c).getString("apiKey", "") ?: ""
    fun setApiKey(c: Context, v: String) = p(c).edit().putString("apiKey", v.trim()).apply()

    fun wakeEnabled(c: Context) = p(c).getBoolean("wakeEnabled", false)
    fun setWakeEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean("wakeEnabled", v).apply()
    fun wakeHour(c: Context) = p(c).getInt("wakeHour", 7)
    fun wakeMin(c: Context) = p(c).getInt("wakeMin", 30)
    fun setWakeTime(c: Context, h: Int, m: Int) = p(c).edit().putInt("wakeHour", h).putInt("wakeMin", m).apply()

    fun checkEnabled(c: Context) = p(c).getBoolean("checkEnabled", false)
    fun setCheckEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean("checkEnabled", v).apply()
    fun checkStart(c: Context) = p(c).getInt("checkStart", 10)
    fun checkEnd(c: Context) = p(c).getInt("checkEnd", 22)
    fun checksPerDay(c: Context) = p(c).getInt("checksPerDay", 2)
    fun setCheckWindow(c: Context, start: Int, end: Int, perDay: Int) = p(c).edit()
        .putInt("checkStart", start.coerceIn(0, 23))
        .putInt("checkEnd", end.coerceIn(start.coerceIn(0, 23) + 1, 24))
        .putInt("checksPerDay", perDay.coerceIn(1, 8)).apply()

    fun lang(c: Context) = p(c).getString("lang", "en-US") ?: "en-US"
    fun setLang(c: Context, v: String) = p(c).edit().putString("lang", v).putString("voice", "").apply()

    // ---- responsibilities: a list Claude keeps up to date (migrated from the old free-text field) ----
    fun respList(c: Context): MutableList<String> {
        val raw = p(c).getString("resp", null)
        if (raw == null) {
            val legacy = (p(c).getString("context", DEFAULT_CONTEXT) ?: DEFAULT_CONTEXT)
                .lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("(Edit") }
            setResp(c, legacy)
            return legacy.toMutableList()
        }
        return try {
            val a = JSONArray(raw); (0 until a.length()).map { a.getString(it) }.toMutableList()
        } catch (_: Exception) { mutableListOf() }
    }
    fun setResp(c: Context, l: List<String>) =
        p(c).edit().putString("resp", JSONArray(l.map { it.trim() }.filter { it.isNotBlank() }.take(25)).toString()).apply()
    fun context(c: Context) = respList(c).joinToString("\n")
    fun setContext(c: Context, v: String) = setResp(c, v.lines())

    // ---- Claude's change log (for undo), plan, and planned calls ----
    fun changes(c: Context): JSONArray = try { JSONArray(p(c).getString("changes", "[]")) } catch (_: Exception) { JSONArray() }
    fun setChanges(c: Context, a: JSONArray) {
        val trimmed = JSONArray()
        val start = maxOf(0, a.length() - 30)
        for (i in start until a.length()) trimmed.put(a.get(i))
        p(c).edit().putString("changes", trimmed.toString()).apply()
    }
    fun plan(c: Context) = p(c).getString("plan", "") ?: ""
    fun setPlan(c: Context, v: String) {
        p(c).edit().putString("plan", v.trim().take(1500)).putLong("planSetAt", System.currentTimeMillis()).apply(); Widgets.refresh(c)
    }
    fun planSetAt(c: Context) = p(c).getLong("planSetAt", 0L)
    fun plannedEnabled(c: Context) = p(c).getBoolean("plannedEnabled", true)
    fun setPlannedEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean("plannedEnabled", v).apply()
    fun plannedCalls(c: Context): List<Pair<Long, String>> = try {
        val a = JSONArray(p(c).getString("planned", "[]"))
        (0 until a.length()).map { val o = a.getJSONObject(it); o.getLong("at") to o.optString("why") }.sortedBy { it.first }
    } catch (_: Exception) { emptyList() }
    fun setPlannedCalls(c: Context, l: List<Pair<Long, String>>) {
        fun prot(w: String) = w.startsWith("You asked: ") || w.startsWith("Auto: ")
        // Merge calls < 10 min apart (a wake-up always wins, then the protected one), never drop his own/auto calls, max 8 total.
        val merged = mutableListOf<Pair<Long, String>>()
        for (call in l.sortedWith(compareBy<Pair<Long, String>> { !Logic.isWake(it.second) }.thenBy { !prot(it.second) }.thenBy { it.first })) {
            if (merged.none { kotlin.math.abs(it.first - call.first) < 10 * 60_000L }) merged.add(call)
        }
        val mine = merged.filter { prot(it.second) }
        val others = merged.filter { !prot(it.second) }.sortedBy { it.first }.take(maxOf(0, 8 - mine.size))
        val a = JSONArray()
        (mine + others).sortedBy { it.first }.forEach { a.put(JSONObject().put("at", it.first).put("why", it.second)) }
        p(c).edit().putString("planned", a.toString()).apply()
        Widgets.refresh(c)
    }
    // ---- call transcripts + chat bridge ----
    fun callLog(c: Context): JSONArray = try { JSONArray(p(c).getString("callLog", "[]")) } catch (_: Exception) { JSONArray() }
    fun addCallLog(c: Context, mode: String, text: String) {
        val a = callLog(c)
        a.put(JSONObject().put("t", System.currentTimeMillis()).put("mode", mode).put("text", text.takeLast(6000)))
        val out = JSONArray()
        for (i in maxOf(0, a.length() - 30) until a.length()) out.put(a.get(i))
        p(c).edit().putString("callLog", out.toString()).apply()
    }
    /** Call-log timestamps whose post-call review failed and must be retried. */
    fun pendingReviews(c: Context): List<Long> = (p(c).getString("pendingReviews", "") ?: "").split(",").mapNotNull { it.toLongOrNull() }
    fun setPendingReviews(c: Context, l: List<Long>) = p(c).edit().putString("pendingReviews", l.distinct().takeLast(10).joinToString(",")).apply()
    fun lastExport(c: Context) = p(c).getLong("lastExport", 0L)
    fun setLastExport(c: Context, t: Long) = p(c).edit().putLong("lastExport", t).apply()

    fun mgrChat(c: Context): JSONArray = try { JSONArray(p(c).getString("mgrChat", "[]")) } catch (_: Exception) { JSONArray() }
    fun setMgrChat(c: Context, a: JSONArray) {
        val out = JSONArray()
        for (i in maxOf(0, a.length() - 40) until a.length()) {
            // The newest line is marked while a personal check-in is on, so it never leaves the phone in a report.
            if (i == a.length() - 1 && personalOn(c)) a.optJSONObject(i)?.put("p", true)
            out.put(a.get(i))
        }
        p(c).edit().putString("mgrChat", out.toString()).apply()
    }

    /** 0 = soft, 1 = balanced, 2 = strict */
    fun tone(c: Context) = p(c).getInt("tone", 1)
    // --- manager brain ---
    /** Calendar event titles to ignore (things he doesn't actually attend). */
    fun calIgnore(c: Context): List<String> = (p(c).getString("calIgnore", "") ?: "").split("\n").filter { it.isNotBlank() }
    fun setCalIgnore(c: Context, l: List<String>) = p(c).edit().putString("calIgnore", l.distinct().joinToString("\n")).apply()
    fun addCalIgnore(c: Context, l: List<String>) =
        p(c).edit().putString("calIgnore", (calIgnore(c) + l.map { it.trim() }).distinct().joinToString("\n")).apply()
    // --- study + goals (one shared picture) ---
    fun ledger(c: Context) = p(c).getString("ledger", "{}") ?: "{}"
    fun setLedger(c: Context, v: String) = p(c).edit().putString("ledger", v).apply()
    fun studyMin(c: Context) = p(c).getInt("studyMin", 45)
    fun setStudyMin(c: Context, v: Int) = p(c).edit().putInt("studyMin", v.coerceIn(10, 240)).apply()
    fun goals(c: Context): JSONArray = try { JSONArray(p(c).getString("goals", "[]")) } catch (_: Exception) { JSONArray() }
    fun setGoals(c: Context, a: JSONArray) = p(c).edit().putString("goals", a.toString()).apply()
    fun masterPlan(c: Context) = p(c).getString("masterPlan", "") ?: ""
    fun setMasterPlan(c: Context, v: String) { p(c).edit().putString("masterPlan", v.trim().take(4500)).apply(); Widgets.refresh(c) }
    fun lastCallEnd(c: Context) = p(c).getLong("lastCallEnd", 0L)
    fun setLastCallEnd(c: Context) = p(c).edit().putLong("lastCallEnd", System.currentTimeMillis()).apply()
    fun planStatus(c: Context) = p(c).getString("planStatus", "never") ?: "never"
    fun setPlanStatus(c: Context, v: String) = p(c).edit().putString("planStatus", v).apply()
    fun dayPlanned(c: Context) = p(c).getString("dayPlanned", "") ?: ""
    fun setDayPlanned(c: Context, v: String) = p(c).edit().putString("dayPlanned", v).apply()
    /** Recent promise outcomes, newest last: "k" kept, "b" broken. */
    fun promiseLog(c: Context) = p(c).getString("promiseLog", "") ?: ""
    fun addPromises(c: Context, kept: Int, broken: Int) {
        val s = (promiseLog(c) + "k".repeat(kept.coerceIn(0, 5)) + "b".repeat(broken.coerceIn(0, 5))).takeLast(20)
        p(c).edit().putString("promiseLog", s).apply()
        Widgets.refresh(c)
    }
    /** 0 easy, 1 normal, 2 tight — from the last 10 promise outcomes. */
    fun pressure(c: Context): Int {
        val l = promiseLog(c).takeLast(10)
        if (l.length < 3) return 1
        val broken = l.count { it == 'b' }.toDouble() / l.length
        return when { broken < 0.3 -> 0; broken < 0.6 -> 1; else -> 2 }
    }
    fun weekReport(c: Context) = p(c).getString("weekReport", "") ?: ""
    fun setWeekReport(c: Context, v: String) = p(c).edit().putString("weekReport", v).apply()
    /** 0 = plain secretary, 1 = strategist mentor (goddess of wisdom). */
    fun persona(c: Context) = p(c).getInt("persona", 0)
    fun setPersona(c: Context, v: Int) = p(c).edit().putInt("persona", v.coerceIn(0, 1)).apply()
    fun setTone(c: Context, v: Int) = p(c).edit().putInt("tone", v.coerceIn(0, 2)).apply()

    /** A one-off wake-up call (asked for in chat) is in progress — allows snoozing while the daily wake-up is off. */
    fun oneOffWake(c: Context) = p(c).getBoolean("oneOffWake", false)
    fun setOneOffWake(c: Context, v: Boolean) = p(c).edit().putBoolean("oneOffWake", v).apply()

    fun lastReview(c: Context) = p(c).getString("lastReview", "never ran") ?: "never ran"
    fun setLastReview(c: Context, v: String) = p(c).edit().putString("lastReview", v).apply()

    // ---- secretary: schedule, calendar, absences, routines ----
    fun scheduleText(c: Context) = p(c).getString("schedule", "") ?: ""
    fun setScheduleText(c: Context, v: String) = p(c).edit().putString("schedule", v).apply()
    fun weeklyText(c: Context) = p(c).getString("weekly", "") ?: ""
    fun setWeeklyText(c: Context, v: String) = p(c).edit().putString("weekly", v).apply()
    fun calendarOn(c: Context) = p(c).getBoolean("calendarOn", false)
    fun setCalendarOn(c: Context, v: Boolean) = p(c).edit().putBoolean("calendarOn", v).apply()
    fun absences(c: Context): JSONArray = try { JSONArray(p(c).getString("absences", "[]")) } catch (_: Exception) { JSONArray() }
    fun addAbsence(c: Context, committee: String, hours: Double, note: String) {
        val a = absences(c)
        a.put(JSONObject().put("t", System.currentTimeMillis()).put("committee", committee).put("hours", hours).put("note", note.take(80)))
        p(c).edit().putString("absences", a.toString()).apply()
    }
    fun setAbsences(c: Context, a: JSONArray) = p(c).edit().putString("absences", a.toString()).apply()
    /** Each committee/course has its own limit; null = unknown (the manager should ask). */
    fun absenceLimit(c: Context, committee: String): Double? = try {
        val o = JSONObject(p(c).getString("absenceLimits", "{}"))
        if (o.has(committee.uppercase())) o.getDouble(committee.uppercase()) else null
    } catch (_: Exception) { null }
    fun setAbsenceLimit(c: Context, committee: String, hours: Double) {
        val o = try { JSONObject(p(c).getString("absenceLimits", "{}")) } catch (_: Exception) { JSONObject() }
        o.put(committee.uppercase(), hours)
        p(c).edit().putString("absenceLimits", o.toString()).apply()
    }
    /** Committees whose exam is over, with the time it ended. Kept here because old timetable lines are deleted after three weeks. */
    fun closedCommittees(c: Context): Map<String, Long> = try {
        val o = JSONObject(p(c).getString("closedCommittees", "{}")); o.keys().asSequence().associateWith { o.getLong(it) }
    } catch (_: Exception) { emptyMap() }
    fun closeCommittee(c: Context, committee: String, at: Long) =
        p(c).edit().putString("closedCommittees", JSONObject(closedCommittees(c) + (committee.uppercase() to at)).toString()).apply()
    /** Replace a committee's recorded absences with one total (idempotent). */
    fun setAbsenceTotal(c: Context, committee: String, hours: Double, note: String) {
        val a = absences(c); val out = JSONArray()
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (!o.optString("committee").equals(committee, true)) out.put(o) }
        out.put(JSONObject().put("t", System.currentTimeMillis()).put("committee", committee.uppercase()).put("hours", hours).put("note", note.take(80)))
        setAbsences(c, out)
    }
    fun reviewOn(c: Context) = p(c).getBoolean("reviewOn", true)
    fun setReviewOn(c: Context, v: Boolean) = p(c).edit().putBoolean("reviewOn", v).apply()
    fun reviewTime(c: Context) = p(c).getString("reviewTime", "21:30") ?: "21:30"
    fun setReviewTime(c: Context, v: String) = p(c).edit().putString("reviewTime", v).apply()
    fun weekPlanOn(c: Context) = p(c).getBoolean("weekPlanOn", true)
    fun setWeekPlanOn(c: Context, v: Boolean) = p(c).edit().putBoolean("weekPlanOn", v).apply()
    fun weekPlanTime(c: Context) = p(c).getString("weekPlanTime", "22:15") ?: "22:15"
    fun setWeekPlanTime(c: Context, v: String) = p(c).edit().putString("weekPlanTime", v).apply()

    // ---- Notion bridge ----
    fun notionKey(c: Context) = p(c).getString("notionKey", "") ?: ""
    fun setNotionKey(c: Context, v: String) = p(c).edit().putString("notionKey", v.trim()).putString("notionInbox", "").putString("notionState", "").apply()
    fun notionPage(c: Context) = p(c).getString("notionPage", "") ?: ""
    fun setNotionPage(c: Context, v: String) = p(c).edit().putString("notionPage", v.trim()).putString("notionInbox", "").putString("notionState", "").apply()
    fun notionInbox(c: Context) = p(c).getString("notionInbox", "") ?: ""
    fun setNotionInbox(c: Context, v: String) = p(c).edit().putString("notionInbox", v).apply()
    fun notionState(c: Context) = p(c).getString("notionState", "") ?: ""
    fun setNotionState(c: Context, v: String) = p(c).edit().putString("notionState", v).apply()
    fun notionStatus(c: Context) = p(c).getString("notionStatus", "not set up") ?: "not set up"
    fun setNotionStatus(c: Context, v: String) = p(c).edit().putString("notionStatus", v).apply()
    fun pendingUpdate(c: Context) = p(c).getString("pendingUpdate", "") ?: ""
    fun setPendingUpdate(c: Context, v: String) = p(c).edit().putString("pendingUpdate", v).apply()

    fun currentReason(c: Context) = p(c).getString("currentReason", "") ?: ""
    fun setCurrentReason(c: Context, v: String) = p(c).edit().putString("currentReason", v).apply()

    fun voiceInterrupt(c: Context) = p(c).getBoolean("voiceInterrupt", true)
    fun setVoiceInterrupt(c: Context, on: Boolean) = p(c).edit().putBoolean("voiceInterrupt", on).apply()
    fun voice(c: Context) = p(c).getString("voice", "") ?: ""
    fun setVoice(c: Context, name: String) = p(c).edit().putString("voice", name).apply()

    fun geminiKey(c: Context) = p(c).getString("geminiKey", "") ?: ""
    fun setGeminiKey(c: Context, v: String) = p(c).edit().putString("geminiKey", v.trim()).apply()

    fun geminiVoiceOn(c: Context) = p(c).getBoolean("geminiVoiceOn2", false)
    fun setGeminiVoiceOn(c: Context, v: Boolean) = p(c).edit().putBoolean("geminiVoiceOn2", v).apply()
    fun geminiVoice(c: Context) = p(c).getString("geminiVoice", "Puck") ?: "Puck"
    fun setGeminiVoice(c: Context, v: String) = p(c).edit().putString("geminiVoice", v).apply()
    fun ttsExhausted(c: Context) = p(c).getString("ttsExhausted", "") ?: ""
    fun setTtsExhausted(c: Context, v: String) = p(c).edit().putString("ttsExhausted", v).apply()

    fun tasks(c: Context) = p(c).getString("tasks", "[]") ?: "[]"
    fun setTasks(c: Context, json: String) { p(c).edit().putString("tasks", json).apply(); Widgets.refresh(c) }
    fun liveModel(c: Context) = p(c).getString("liveModel", "") ?: ""
    fun setLiveModel(c: Context, m: String) = p(c).edit().putString("liveModel", m).apply()

    fun snoozes(c: Context) = p(c).getInt("snoozes", 0)
    fun setSnoozes(c: Context, n: Int) = p(c).edit().putInt("snoozes", n).apply()

    fun notes(c: Context) = p(c).getString("notes", "") ?: ""
    fun addNote(c: Context, note: String) {
        val lines = (notes(c).lines().filter { it.isNotBlank() } + note.replace("\n", " ")).takeLast(40)
        p(c).edit().putString("notes", lines.joinToString("\n")).apply()
    }
    /** One line the manager wants Athena to tell him: what it moved/cut for him to protect exams and sleep. */
    fun moved(c: Context): String {
        val at = p(c).getLong("movedAt", 0L)
        return if (System.currentTimeMillis() - at < 18 * 3_600_000L) p(c).getString("moved", "") ?: "" else ""
    }
    fun setMoved(c: Context, v: String) = p(c).edit().putString("moved", v.trim().take(200)).putLong("movedAt", System.currentTimeMillis()).apply()
    fun clearMoved(c: Context) = p(c).edit().putString("moved", "").apply()
    /** v11: the mentor persona becomes the default once (he can still switch back in settings). */
    fun migrateV11(c: Context) {
        if (flag(c, "athenaV11")) return
        setPersona(c, 1)
        setFlag(c, "athenaV11")
    }
    fun setNotesRaw(c: Context, v: String) = p(c).edit().putString("notes", v).apply()
    fun flag(c: Context, k: String) = p(c).getBoolean("flag_$k", false)
    fun setFlag(c: Context, k: String) = p(c).edit().putBoolean("flag_$k", true).apply()
    /** Remove notes by 1-based number. */
    fun dropNotes(c: Context, numbers: List<Int>) {
        val all = notes(c).lines().filter { it.isNotBlank() }
        val keep = all.filterIndexed { i, _ -> (i + 1) !in numbers }
        p(c).edit().putString("notes", keep.joinToString("\n")).apply()
    }
    fun quietUntil(c: Context) = p(c).getLong("quietUntil", 0L)
    fun setQuietUntil(c: Context, t: Long) = p(c).edit().putLong("quietUntil", t).apply()
    fun clearNotes(c: Context) = p(c).edit().putString("notes", "").apply()

    // ---- long-term profile of him (rewritten weekly by Sonnet) ----
    fun profile(c: Context) = p(c).getString("profile", "") ?: ""
    fun profileAt(c: Context) = p(c).getLong("profileAt", 0L)
    fun setProfile(c: Context, v: String) = p(c).edit().putString("profile", v.trim().take(1500))
        .putLong("profileAt", System.currentTimeMillis()).apply()
    fun clearProfile(c: Context) = p(c).edit().putString("profile", "").putLong("profileAt", 0L).apply()

    // ---- one mind: self-check, lessons, guilt push (v12) ----
    private fun s(c: Context, k: String, d: String = "") = p(c).getString(k, d) ?: d
    private fun put(c: Context, k: String, v: String) = p(c).edit().putString(k, v).apply()
    fun issues(c: Context) = s(c, "issues", "[]")
    fun setIssues(c: Context, v: String) = put(c, "issues", v)
    fun askedIssues(c: Context) = s(c, "askedIssues", "{}")
    fun setAskedIssues(c: Context, v: String) = put(c, "askedIssues", v)
    /** One question Claude chat wants Athena to ask him. */
    fun chatQuestion(c: Context) = s(c, "chatQuestion")
    fun setChatQuestion(c: Context, v: String) = put(c, "chatQuestion", v.trim().take(200))
    /** Issues Claude chat settled. */
    fun resolved(c: Context): Set<String> = s(c, "resolved").split("\n").filter { it.isNotBlank() }.toSet()
    fun addResolved(c: Context, l: List<String>) = put(c, "resolved", (resolved(c) + l).toList().takeLast(40).joinToString("\n"))
    fun fixes(c: Context) = s(c, "fixes")
    fun addFixes(c: Context, l: List<String>) =
        put(c, "fixes", (fixes(c).lines().filter { it.isNotBlank() } + l.map { it.replace("\n", " ") }).takeLast(12).joinToString("\n"))
    fun checkStatus(c: Context) = s(c, "checkStatus", "never ran")
    fun setCheckStatus(c: Context, v: String) = put(c, "checkStatus", v)
    fun slips(c: Context) = s(c, "slips", "[]")
    fun setSlips(c: Context, v: String) = put(c, "slips", v)
    fun lessons(c: Context) = s(c, "lessons", "[]")
    fun setLessons(c: Context, v: String) = put(c, "lessons", v)
    fun lessonsAt(c: Context) = p(c).getLong("lessonsAt", 0L)
    fun setLessonsAt(c: Context, t: Long) = p(c).edit().putLong("lessonsAt", t).apply()
    fun selfReview(c: Context) = s(c, "selfReview")
    fun setSelfReview(c: Context, v: String) = put(c, "selfReview", v)
    fun mindDay(c: Context) = s(c, "mindDay")
    fun setMindDay(c: Context, v: String) = put(c, "mindDay", v)
    fun mindTry(c: Context) = p(c).getLong("mindTry", 0L)
    fun setMindTry(c: Context, t: Long) = p(c).edit().putLong("mindTry", t).apply()
    fun guiltOn(c: Context) = p(c).getBoolean("guiltOn", true)
    fun setGuiltOn(c: Context, v: Boolean) = p(c).edit().putBoolean("guiltOn", v).apply()
    fun guiltLast(c: Context) = s(c, "guiltLast")
    fun setGuiltLast(c: Context, v: String) = put(c, "guiltLast", v)

    // ---- v13: stop switch, texts before calls, review, offline voice ----
    /** 0 = calls on, 1 = only wake-ups ring, 2 = nothing rings. */
    fun callStop(c: Context) = p(c).getInt("callStop", 0)
    fun setCallStop(c: Context, v: Int) = p(c).edit().putInt("callStop", v.coerceIn(0, 2)).apply()
    /** The text he hasn't reacted to yet: {"why":…, "at":…, "review":bool} or "". */
    fun nudge(c: Context) = s(c, "nudge")
    fun setNudge(c: Context, v: String) = put(c, "nudge", v)
    fun reviewedDay(c: Context) = s(c, "reviewedDay")
    fun setReviewedDay(c: Context, v: String) = put(c, "reviewedDay", v)
    fun reviewVoice(c: Context) = p(c).getBoolean("reviewVoice", true)
    fun setReviewVoice(c: Context, v: Boolean) = p(c).edit().putBoolean("reviewVoice", v).apply()
    /** After a personal check-in the chat stays personal for a while. */
    fun personalOn(c: Context) = System.currentTimeMillis() < p(c).getLong("personalUntil", 0L)
    fun setPersonal(c: Context, on: Boolean) = p(c).edit().putLong("personalUntil", if (on) System.currentTimeMillis() + 2 * 3_600_000L else 0L).apply()
    fun personalNote(c: Context) { addNote(c, java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date()) + ": Personal check-in. Private, not a commitment.") }
    /** How often each task was pushed to another day: {"task text": n}. */
    fun moves(c: Context) = s(c, "moves", "{}")
    fun setMoves(c: Context, v: String) = put(c, "moves", v)
    /** Things he typed without internet, for Claude to sort later: [{"t":…, "x":…}]. */
    fun later(c: Context): JSONArray = try { JSONArray(s(c, "later", "[]")) } catch (_: Exception) { JSONArray() }
    @Synchronized fun addLater(c: Context, text: String) {
        val a = later(c); a.put(JSONObject().put("t", System.currentTimeMillis()).put("x", text.take(400)))
        while (a.length() > 30) a.remove(0)
        put(c, "later", a.toString())
    }
    @Synchronized fun dropLater(c: Context, n: Int) { val a = later(c); repeat(n) { if (a.length() > 0) a.remove(0) }; put(c, "later", a.toString()) }
    /** Recorded line for one morning: "yyyy-MM-dd|text". */
    fun wakeDayLine(c: Context) = s(c, "wakeDayLine")
    fun setWakeDayLine(c: Context, v: String) = put(c, "wakeDayLine", v)
    /** "yyyy-MM-dd|n" lines recorded today, so the free quota lasts. */
    fun wakeRec(c: Context) = s(c, "wakeRec")
    fun setWakeRec(c: Context, v: String) = put(c, "wakeRec", v)
    fun gemmaDownload(c: Context) = p(c).getLong("gemmaDownload", 0L)
    fun setGemmaDownload(c: Context, v: Long) = p(c).edit().putLong("gemmaDownload", v).apply()

    // ---- watchdog (surprise calls) ----
    fun watchOn(c: Context) = p(c).getBoolean("watchOn", true)
    fun setWatchOn(c: Context, v: Boolean) = p(c).edit().putBoolean("watchOn", v).apply()
    fun nightWatchOn(c: Context) = p(c).getBoolean("nightWatchOn", true)
    fun setNightWatchOn(c: Context, v: Boolean) = p(c).edit().putBoolean("nightWatchOn", v).apply()
    fun lightsOut(c: Context) = p(c).getString("lightsOut", "23:30") ?: "23:30"
    fun setLightsOut(c: Context, v: String) = p(c).edit().putString("lightsOut", v).apply()
    fun lastSurprise(c: Context) = p(c).getLong("lastSurprise", 0L)
    fun setLastSurprise(c: Context) = p(c).edit().putLong("lastSurprise", System.currentTimeMillis()).apply()
    fun surpriseDay(c: Context) = p(c).getString("surpriseDay", "") ?: ""
    fun surpriseCount(c: Context) = p(c).getInt("surpriseCount", 0)
    fun setSurpriseCount(c: Context, day: String, n: Int) = p(c).edit().putString("surpriseDay", day).putInt("surpriseCount", n).apply()
    fun blockFired(c: Context) = p(c).getString("blockFired", "") ?: ""
    fun setBlockFired(c: Context, v: String) = p(c).edit().putString("blockFired", v).apply()
    fun watchLog(c: Context) = p(c).getString("watchLog", "") ?: ""
    fun setWatchLog(c: Context, v: String) = p(c).edit().putString("watchLog", v).apply()
    fun nightFired(c: Context) = p(c).getString("nightFired", "") ?: ""
    fun setNightFired(c: Context, v: String) = p(c).edit().putString("nightFired", v).apply()
}
