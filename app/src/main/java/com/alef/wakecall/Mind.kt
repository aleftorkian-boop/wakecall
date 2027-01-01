package com.alef.wakecall

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * One mind: the voice (Gemini), the manager (Claude in the app) and Claude chat all read the same short "current truth".
 *  - check(): free, on the phone, after every change: compares schedule, plan, calls, tasks, reminders and wake-up time.
 *  - dailyIfDue(): once a day Claude compares what was said on calls with what was saved.
 *  - weeklyIfDue(): once a week Athena reviews her own slips and picks a few lessons to try.
 */
object Mind {
    private val day get() = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val full get() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    private val hm get() = SimpleDateFormat("HH:mm", Locale.US)
    @Volatile private var busy = false

    private fun minOf(t: Long) = Calendar.getInstance().apply { timeInMillis = t }.let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
    private fun arr(s: String): JSONArray = try { JSONArray(s) } catch (_: Exception) { JSONArray() }
    private fun objs(a: JSONArray) = (0 until a.length()).mapNotNull { a.optJSONObject(it) }

    // ---------- the shared truth ----------

    const val ORDER = "If sources disagree: what Alef said last > the schedule > the master plan > the day plan > old notes."

    /** Same text for the voice, the manager and the report. Read-only. */
    fun truth(c: Context): String {
        val now = System.currentTimeMillis()
        val m = minOf(now)
        val left = Schedule.blocks(c, 0).filter { it.end > now }
            .joinToString("; ") { "${hm.format(Date(it.start))}-${hm.format(Date(it.end))} ${it.title.take(45)}" }
        val block = if (Watchdog.planFresh(c)) Watchdog.todayBlocks(c).filter { it.second > m }.minByOrNull { it.first } else null
        val call = Prefs.plannedCalls(c).firstOrNull { it.first > now && Calls.wanted(c, it.second) && !Calls.blocked(c, Logic.isWake(it.second)) }
        val sb = StringBuilder()
        sb.append("- Still fixed today: ${left.ifBlank { "nothing" }}\n")
        sb.append("- ${if (block != null && block.first <= m) "Plan block now" else "Next plan block"}: " +
            (block?.let { "${Logic.hm(it.first)}-${Logic.hm(it.second)} ${it.third.take(60)}" } ?: "none") + "\n")
        sb.append("- Next call: ${call?.let { full.format(Date(it.first)) + " (" + it.second.take(60) + ")" } ?: "none"}\n")
        if (Prefs.callStop(c) != Calls.ON) sb.append("- CALLS STOPPED BY HIM: ${Calls.label(c)}. Don't promise a call; he can turn them back on.\n")
        sb.append("- Daily wake-up: ${if (Prefs.wakeEnabled(c) && !Calls.blocked(c, true)) "%02d:%02d".format(Locale.US, Prefs.wakeHour(c), Prefs.wakeMin(c)) else "off"}\n")
        sb.append("- Absences: ${Report.absencesText(c).lines().first()}\n")
        val iss = issues(c)
        if (iss.isNotEmpty()) sb.append("- NOT SETTLED YET (don't state these as facts): ${iss.take(4).joinToString("; ") { it.text }}\n")
        sb.append("- $ORDER")
        return sb.toString()
    }

    // ---------- the free check on the phone ----------

    fun issues(c: Context): List<Logic.Issue> = objs(arr(Prefs.issues(c))).map { Logic.Issue(it.optString("k"), it.optString("t"), it.optString("q")) }

    private fun save(c: Context, l: List<Logic.Issue>) {
        val a = JSONArray()
        l.distinctBy { it.key }.take(12).forEach { a.put(JSONObject().put("k", it.key).put("t", it.text).put("q", it.ask)) }
        Prefs.setIssues(c, a.toString())
    }

    /** Fix what is clearly wrong, keep a list of the rest. Cheap: no network. */
    @Synchronized fun check(c: Context) {
        try {
            val now = System.currentTimeMillis()
            val today = day.format(Date(now))
            val fixed = mutableListOf<String>()

            // Reminders for a day that has passed.
            val cal = Calendar.getInstance()
            val gone = Prefs.respList(c).filter { Logic.expiredReminder(it, cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH)) }
            if (gone.isNotEmpty()) {
                val log = Prefs.changes(c)
                gone.forEach { log.put(JSONObject().put("t", now).put("k", "remove").put("a", it)); fixed.add("removed expired \"${it.take(50)}\"") }
                Prefs.setResp(c, Prefs.respList(c).filter { it !in gone })
                Prefs.setChanges(c, log)
            }
            // A committee whose exam is over is closed for good: its absences never come up again.
            val exams = Schedule.examEnds(c)
            Prefs.absences(c).let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("committee") } }.distinct().forEach { k ->
                val end = Logic.committeeEnded(k, now, exams) ?: return@forEach
                if ((Prefs.closedCommittees(c)[k.uppercase()] ?: 0L) < end) { Prefs.closeCommittee(c, k, end); fixed.add("closed $k: its exam is over, absences no longer count") }
            }
            // The same task twice.
            val tasks = objs(arr(Prefs.tasks(c)))
            val uniq = tasks.distinctBy { it.optString("task").trim().lowercase() + it.optString("status") }
            if (uniq.size < tasks.size) { Prefs.setTasks(c, JSONArray(uniq).toString()); fixed.add("merged ${tasks.size - uniq.size} duplicate task(s)") }
            // Her own calls in the middle of his night (his requests and wake-ups stay).
            val lo = Prefs.lightsOut(c).split(":").map { it.toIntOrNull() ?: 0 }.let { it[0] * 60 + it.getOrElse(1) { 0 } }
            val wake = Prefs.wakeHour(c) * 60 + Prefs.wakeMin(c)
            if (Prefs.wakeEnabled(c) && lo > wake) {
                val calls = Prefs.plannedCalls(c)
                val bad = calls.filter { !it.second.startsWith(Report.ASKED) && !Logic.isWake(it.second) && minOf(it.first).let { m -> m >= lo || m < wake } }
                if (bad.isNotEmpty()) {
                    Prefs.setPlannedCalls(c, calls - bad.toSet()); Scheduler.schedulePlanned(c)
                    bad.forEach { fixed.add("dropped her ${hm.format(Date(it.first))} call (inside his sleep)") }
                }
            }

            val out = mutableListOf<Logic.Issue>()
            fun spans(off: Int) = Schedule.blocks(c, off).filter { it.end > it.start && it.end - it.start < 20 * 3_600_000L }
                .map { Logic.Span(minOf(it.start), minOf(it.end), it.title) }.filter { it.end > it.start }
            val plan = if (Watchdog.planFresh(c)) Watchdog.todayBlocks(c).map { Logic.Span(it.first, it.second, it.third) } else emptyList()
            val m = minOf(now)
            out += Logic.dayConflicts(today, spans(0).filter { it.end > m }, plan.filter { it.end > m }, Prefs.calIgnore(c))
            out += Logic.dayConflicts(day.format(Date(now + 86_400_000L)), spans(1), emptyList(), emptyList())
            // Will the wake-up get him to the first thing in time?
            for (off in 0..1) {
                val first = spans(off).minByOrNull { it.start } ?: continue
                if (first.start >= 12 * 60 || (off == 0 && m > first.start)) continue
                val d = day.format(Date(now + off * 86_400_000L))
                if (!Prefs.wakeEnabled(c) || Calls.blocked(c, true)) {
                    if (Calls.blocked(c, true) || Prefs.plannedCalls(c).none { Logic.isWake(it.second) && day.format(Date(it.first)) == d })
                        out.add(Logic.Issue("$d nowake", "no wake-up call before \"${first.text.take(40)}\" at ${Logic.hm(first.start)} on $d"))
                } else if (first.start - wake < 60 && (off == 1 || m < wake)) out.add(Logic.Issue("$d latewake",
                    "wake-up ${Logic.hm(wake)} is too late for \"${first.text.take(40)}\" at ${Logic.hm(first.start)} on $d"))
            }
            // Deadlines that went by without a word.
            tasks.filter { it.optString("status") != "done" && it.optString("due").length >= 10 && it.optString("due").take(10) < today &&
                it.optString("due").matches(Regex("""\d{4}-\d{2}-\d{2}.*""")) }
                .forEach { out.add(Logic.Issue("overdue ${it.optString("task").take(40)}", "task \"${it.optString("task").take(50)}\" was due ${it.optString("due")}",
                    "${it.optString("task").take(60)} was due ${it.optString("due").take(10)}. Done, or should I move it?")) }
            objs(Prefs.goals(c)).filter { it.optString("due").let { d -> d.length >= 10 && d.take(10) < today } }
                .forEach { out.add(Logic.Issue("goal ${it.optString("t").take(40)}", "goal \"${it.optString("t").take(50)}\" is past its date ${it.optString("due")}")) }

            // Keep what the daily check found today; drop what Claude chat marked as settled.
            val daily = issues(c).filter { it.key.startsWith("said ") && it.key.contains(today) || it.key.startsWith("said ") && it.key.contains(day.format(Date(now - 86_400_000L))) }
            save(c, (out + daily).filter { it.key !in Prefs.resolved(c) })
            if (fixed.isNotEmpty()) Prefs.addFixes(c, fixed.map { full.format(Date(now)) + " " + it })
            Prefs.setCheckStatus(c, "OK ${SimpleDateFormat("EEE HH:mm", Locale.US).format(Date(now))}")
        } catch (e: Exception) {
            Prefs.setCheckStatus(c, "failed: ${e.javaClass.simpleName} ${e.message?.take(60)}")
        }
    }

    /** One thing only he can answer; each is asked at most once a day. Claude chat's question goes first. */
    fun question(c: Context, mode: String): String {
        if (mode == Scheduler.MODE_WAKE || Manager.isSpar(c, mode) || Prefs.currentReason(c).contains("follow-up")) return ""
        val pick = openQuestion(c, tasksToo = true) ?: return ""
        markAsked(c, pick.first)
        return pick.second
    }

    /** The next question only he can answer, without marking it as asked. tasksToo = also overdue tasks (the review has cards for those). */
    fun openQuestion(c: Context, tasksToo: Boolean = false): Pair<String, String>? {
        val asked = try { JSONObject(Prefs.askedIssues(c)) } catch (_: Exception) { JSONObject() }
        val now = System.currentTimeMillis()
        val chat = Prefs.chatQuestion(c)
        if (chat.isNotBlank()) return "chat" to chat
        return issues(c).firstOrNull { it.ask.isNotBlank() && (tasksToo || !it.key.startsWith("overdue ")) && now - asked.optLong(it.key, 0L) > 20 * 3_600_000L }
            ?.let { it.key to it.ask }
    }

    fun markAsked(c: Context, key: String) {
        val asked = try { JSONObject(Prefs.askedIssues(c)) } catch (_: Exception) { JSONObject() }
        val now = System.currentTimeMillis()
        val keep = JSONObject()
        asked.keys().forEach { k -> if (now - asked.optLong(k) < 7 * 86_400_000L) keep.put(k, asked.optLong(k)) }
        Prefs.setAskedIssues(c, keep.put(key, now).toString())
        if (key == "chat") Prefs.setChatQuestion(c, "")
    }

    // ---------- slips: her own failures ----------

    fun slip(c: Context, kind: String, text: String = "") {
        val a = arr(Prefs.slips(c))
        a.put(JSONObject().put("t", System.currentTimeMillis()).put("k", kind).put("x", text.take(140)))
        val out = JSONArray()
        for (i in maxOf(0, a.length() - 80) until a.length()) out.put(a.get(i))
        Prefs.setSlips(c, out.toString())
    }

    private fun slipsBetween(c: Context, from: Long, to: Long) = objs(arr(Prefs.slips(c))).filter { it.optLong("t") in from until to }

    private fun counts(l: List<JSONObject>) = l.groupingBy { it.optString("k") }.eachCount().entries
        .sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${it.value}" }.ifBlank { "none" }

    fun slipsText(c: Context): String {
        val now = System.currentTimeMillis(); val w = 7 * 86_400_000L
        val week = slipsBetween(c, now - w, now + 1)
        return "This week: ${counts(week)}. Week before: ${counts(slipsBetween(c, now - 2 * w, now - w))}." +
            week.filter { it.optString("x").isNotBlank() }.takeLast(8).joinToString("") { "\n- ${full.format(Date(it.optLong("t")))} ${it.optString("k")}: ${it.optString("x")}" }
    }

    // ---------- lessons ----------

    fun lessons(c: Context) = objs(arr(Prefs.lessons(c)))
    private fun active(c: Context) = lessons(c).filter { it.optString("s") == "trial" || it.optString("s") == "kept" }

    /** For the voice and the planner. */
    fun lessonsText(c: Context) = active(c).joinToString("\n") { "- ${it.optString("r")}" + if (it.optString("s") == "trial") " (trying this week)" else "" }

    fun lessonsReport(c: Context) = lessons(c).takeLast(14).joinToString("\n") {
        "- [${it.optString("s")}] ${it.optString("r")}" + it.optString("w").takeIf { w -> w.isNotBlank() }?.let { w -> " — $w" }.orEmpty() }.ifBlank { "(none yet)" }

    fun undoLesson(c: Context, id: Long) {
        val l = lessons(c)
        l.filter { it.optLong("id") == id }.forEach { it.put("s", "undone") }
        Prefs.setLessons(c, JSONArray(l).toString())
    }

    // ---------- Claude's jobs ----------

    private fun json(r: String): JSONObject? {
        val i = r.indexOf('{'); val j = r.lastIndexOf('}')
        if (r.startsWith("[ERROR]") || i < 0 || j <= i) return null
        val raw = r.substring(i, j + 1)
        return try { JSONObject(raw) } catch (_: Exception) { try { JSONObject(Brain.lenient(raw)) } catch (_: Exception) { null } }
    }

    /** Runs whichever job is due. Blocking; call off the main thread. At most one Claude call each time. */
    fun housekeeping(c: Context, afterCall: Boolean = false) {
        if (busy || Prefs.apiKey(c).isBlank()) return
        val now = System.currentTimeMillis()
        // After a failure wait an hour: a broken reply must not eat his API credit.
        if (now - Prefs.mindTry(c) < 3_600_000L) return
        val m = minOf(now)
        val daily = Prefs.mindDay(c) != day.format(Date(now)) && (m >= 22 * 60 || (afterCall && m >= 21 * 60 + 15))
        val weekly = now - Prefs.lessonsAt(c) > 6 * 86_400_000L + 12 * 3_600_000L &&
            Calendar.getInstance().let { it.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY && m >= 20 * 60 || now - Prefs.lessonsAt(c) > 8 * 86_400_000L && Prefs.lessonsAt(c) > 0L }
        if (!daily && !weekly) return
        busy = true
        try {
            Prefs.setMindTry(c, now)
            if (if (daily) dailyCheck(c) else weeklyReview(c)) Prefs.setMindTry(c, 0L)
        } finally { busy = false }
    }

    /** Was everything he said on today's calls saved, and did the voice tell him anything that isn't true? */
    fun dailyCheck(c: Context): Boolean {
        val now = System.currentTimeMillis()
        val today = day.format(Date(now))
        val log = objs(Prefs.callLog(c)).filter { now - it.optLong("t") < 24 * 3_600_000L }
        check(c)
        if (log.isEmpty()) { Prefs.setMindDay(c, today); return true }
        val calls = log.joinToString("\n") { "--- ${full.format(Date(it.optLong("t")))} (${it.optString("mode")}):\n${it.optString("text").takeLast(1500)}" }.takeLast(8000)
        val system = """
You check that an assistant's parts agree. Compare what was SAID on Alef's calls in the last 24 h with what is SAVED. Speech recognition garbles his words, so act only on what is clear. Return ONLY JSON:
{"schedule_add":["yyyy-MM-dd HH:mm-HH:mm Title"],
 "lectures":[{"title":"part of the title","date":"yyyy-MM-dd","status":"missed|attended|studied|reviewed"}],
 "open":[{"t":"what disagrees, one short line","q":"one short question only Alef can answer, or empty"}],
 "mistakes":["what the voice did wrong, one short line each"]}
- schedule_add: only a new fixed event he stated himself with BOTH date and time, missing from the schedule. lectures: only a status he stated himself that the ledger doesn't show.
- open: anything else that disagrees (max 3). Never guess which side is right. Don't repeat NOT SETTLED items.
- mistakes: wrong facts, two questions at once, repeating a demand after he gave a real constraint, promising something it can't do (max 3).
- Empty lists when all is fine. English, no line breaks inside strings.
""".trim()
        val user = "Now: ${full.format(Date(now))}\nCURRENT TRUTH:\n${truth(c)}\nSCHEDULE:\n${Schedule.context(c)}\nTASKS:\n${Manager.tasksText(c)}\nPLAN:\n${Prefs.plan(c)}\n" +
            "LECTURES:\n${Study.ledgerText(c).takeLast(2500)}\nNOTES:\n${Prefs.notes(c).lines().takeLast(8).joinToString("\n")}\n\nCALLS:\n$calls"
        val j = json(Claude.chat(c, system, listOf("user" to user), 700)) ?: return false
        val safe = JSONObject()
        j.optJSONArray("schedule_add")?.let { a ->
            val ok = (0 until a.length()).map { a.optString(it) }.filter { it.length > 16 && it.take(10) >= today }.take(3)
            if (ok.isNotEmpty()) safe.put("schedule_add", JSONArray(ok))
        }
        j.optJSONArray("lectures")?.let { a ->
            val ok = objs(a).filter { it.optString("title").length > 3 && it.optString("date").length == 10 }.take(5)
            if (ok.isNotEmpty()) safe.put("lectures", JSONArray(ok))
        }
        if (safe.length() > 0) Report.parse(Report.MARK + safe.toString())?.let { p ->
            Report.apply(c, p)
            Prefs.addFixes(c, listOf(full.format(Date(now)) + " from calls: " + p.summary.replace("\n", "; ") + " " + safe.toString().take(160)))
        }
        val open = j.optJSONArray("open")?.let { objs(it) }.orEmpty().filter { it.optString("t").isNotBlank() }.take(3)
            .mapIndexed { i, o -> Logic.Issue("said $today $i", o.optString("t").take(140), o.optString("q").take(140)) }
        save(c, issues(c).filter { !it.key.startsWith("said $today") } + open)
        j.optJSONArray("mistakes")?.let { a -> for (i in 0 until minOf(a.length(), 3)) slip(c, "voice mistake", a.optString(i)) }
        Prefs.setMindDay(c, today)
        NotionSync.syncAsync(c)
        return true
    }

    /** She reviews herself: drop lessons that didn't help, keep the ones that did, try up to 3 new ones. */
    fun weeklyReview(c: Context): Boolean {
        val now = System.currentTimeMillis()
        val ls = lessons(c)
        val calls = objs(Prefs.callLog(c)).filter { now - it.optLong("t") < 7 * 86_400_000L }
        if (calls.size < 3) { Prefs.setLessonsAt(c, now); return true }
        val system = """
You are Athena, Alef's phone assistant, reviewing YOUR OWN week honestly. The question is what YOU did badly, not what he did. Return ONLY JSON:
{"verdicts":[{"id":number,"keep":true,"why":"evidence, few words"}],
 "new":[{"rule":"one concrete instruction to yourself","why":"what happened this week, few words"}],
 "code":["a change only a new app version can make"],
 "review":"max 60 words: where I failed, what I'm changing"}
- verdicts: one for every lesson marked trial or kept. keep=true only if this week's calls show it helped; no evidence for a trial lesson = false.
- new: at most 3, only for something that happened at least twice. You may change ONLY your wording, your timing inside the allowed hours, and how you ask questions.
- FORBIDDEN in lessons: anything about wake-up calls, attendance, sleep times, settings, exam priorities, or being harsher, colder or less honest. A lesson that makes calls pleasanter by letting him off his exams is a bad lesson.
- Don't propose again anything marked undone or dropped.
- English, plain strings, no line breaks inside them.
""".trim()
        val user = "SLIPS:\n${slipsText(c)}\n\nPRESSURE: ${Brain.pressureText(c)}\n\nLESSONS:\n" +
            ls.joinToString("\n") { "id ${it.optLong("id")} [${it.optString("s")}] ${it.optString("r")}" }.ifBlank { "(none yet)" } +
            "\n\nWHO HE IS:\n${Prefs.profile(c)}\n\nCALLS THIS WEEK:\n" +
            calls.joinToString("\n") { "--- ${full.format(Date(it.optLong("t")))} (${it.optString("mode")}):\n${it.optString("text").takeLast(700)}" }.takeLast(13000)
        val j = json(Claude.chat(c, system, listOf("user" to user), 1000, Claude.SMART)) ?: return false
        val v = j.optJSONArray("verdicts")?.let { objs(it) }.orEmpty().associateBy { it.optLong("id") }
        // He may have undone one while Claude was thinking: work on the fresh list.
        val cur = lessons(c)
        cur.filter { it.optString("s") == "trial" || it.optString("s") == "kept" }.forEach { l ->
            val d = v[l.optLong("id")]
            if (d == null) { if (l.optString("s") == "trial") l.put("s", "dropped").put("w", "no evidence it helped") }
            else l.put("s", if (d.optBoolean("keep")) "kept" else "dropped").put("w", d.optString("why").take(120))
        }
        // At most 6 kept, so her instructions don't grow forever.
        cur.filter { it.optString("s") == "kept" }.dropLast(6).forEach { it.put("s", "dropped").put("w", "made room for newer lessons") }
        val known = cur.map { it.optString("r").lowercase() }.toSet()
        val add = j.optJSONArray("new")?.let { objs(it) }.orEmpty()
            .filter { Logic.lessonAllowed(it.optString("rule")) && it.optString("rule").trim().lowercase() !in known }.take(3)
            .mapIndexed { i, o -> JSONObject().put("id", now / 1000 * 10 + i).put("s", "trial").put("r", o.optString("rule").trim()).put("w", o.optString("why").take(120)) }
        Prefs.setLessons(c, JSONArray((cur + add).takeLast(30)).toString())
        val code = j.optJSONArray("code")?.let { a -> (0 until minOf(a.length(), 4)).map { a.optString(it).take(160) } }.orEmpty()
        Prefs.setSelfReview(c, SimpleDateFormat("EEE d MMM", Locale.US).format(Date(now)) + ": " + j.optString("review").take(500) +
            code.joinToString("") { "\nNeeds an app update: $it" })
        Prefs.setLessonsAt(c, now)
        NotionSync.syncAsync(c)
        return true
    }

    /** The "still up?" follow-up got no answer: ring a real wake-up call in 3 minutes. */
    fun asleepAgain(c: Context, reason: String): Boolean {
        if (!reason.contains("follow-up")) return false
        slip(c, "fell asleep after the wake-up call")
        Prefs.setPlannedCalls(c, Prefs.plannedCalls(c) + (System.currentTimeMillis() + 3 * 60_000L to Report.AUTO + "Wake-up: he fell asleep again"))
        Scheduler.schedulePlanned(c)
        return true
    }

    // ---------- the morning guilt push ----------

    private val COMMITTEE = Regex("\\(|pbl|lab|clinical skill|med305", RegexOption.IGNORE_CASE)
    private val NOT_COMMITTEE = Regex("turk301|eng.?301|med307|med321|elective|advisor|career|shift|ebri[sş]em|therapy|date|turkish", RegexOption.IGNORE_CASE)

    /** True facts only: one thing that already went wrong (a different one each morning) and what today costs. "" when off or nothing to say. */
    fun guilt(c: Context): String {
        if (!Prefs.guiltOn(c)) return ""
        val now = System.currentTimeMillis()
        if (minOf(now) !in 4 * 60 until 12 * 60) return "" // mornings only, not an evening nap
        val today = day.format(Date(now))
        val classes = Schedule.blocks(c, 0).filter { it.end > now && COMMITTEE.containsMatchIn(it.title) && !NOT_COMMITTEE.containsMatchIn(it.title) }
        val abs = Report.absencesText(c).lines().first()
        val ls = Study.lectures(c)
        val exam = Study.nextExam(c)
        val days = exam?.let { ((it.first - now) / 86_400_000L).toInt() }
        // A free day between committees: nothing is at stake, so there is nothing to push with.
        if (classes.isEmpty() && ls.none { it.status == "missed" || it.status == "attended" }) return ""
        val facts = mutableListOf<Pair<String, String>>()
        if (abs.contains("used")) facts.add("absences" to "Absences so far: $abs.")
        ls.count { it.status == "missed" }.takeIf { it > 0 }?.let { n -> facts.add("missed" to "He missed $n lectures of this committee and hasn't caught up on them.") }
        Prefs.promiseLog(c).takeLast(10).takeIf { it.length >= 5 }?.let { p ->
            val kept = p.count { it == 'k' }
            if (kept * 2 < p.length) facts.add("promises" to "He kept $kept of his last ${p.length} promises to himself.") }
        if (days != null && days in 0..30 && ls.isNotEmpty()) facts.add("exam" to "${if (days == 0) "The exam is today" else "$days days to the ${exam.second}"}, and " +
            "${ls.count { it.status == "studied" || it.status == "reviewed" }} of ${ls.size} lectures are studied.")
        if (facts.isEmpty()) return ""
        // Same fact for call-backs on one morning, the next one tomorrow.
        val last = Prefs.guiltLast(c).split("|")
        val pick = if (last.getOrNull(0) == today) facts.firstOrNull { it.first == last.getOrNull(1) } ?: facts.first()
            else facts[(facts.indexOfFirst { it.first == last.getOrNull(1) } + 1) % facts.size]
        Prefs.setGuiltLast(c, "$today|${pick.first}")

        val hours = classes.sumOf { it.end - it.start } / 3_600_000.0
        val leftH = Regex("""(-?[\d.,]+) h left""").find(abs)?.groupValues?.get(1)?.replace(",", ".")?.toDoubleOrNull()
        val cost = when {
            classes.isEmpty() -> "No committee class today. If he stays in bed, today's first study block dies and its lectures move onto days that are already full."
            leftH != null && hours > leftH -> "Today: ${classes.joinToString("; ") { "${hm.format(Date(it.start))}-${hm.format(Date(it.end))} ${it.title.take(40)}" }}. " +
                "That is about ${"%.1f".format(Locale.US, hours)} h and he has ${maxOf(leftH, 0.0)} h of absence left. Missing it puts him over the limit, and over the limit means he is barred from the committee exam."
            else -> "Today: ${classes.joinToString("; ") { "${hm.format(Date(it.start))} ${it.title.take(40)}" }}. Every class he skips uses up absence hours and comes back as another lecture to catch up on before the exam."
        }
        return "ALREADY WENT WRONG: ${pick.second}\nIF HE STAYS IN BED: $cost"
    }
}
