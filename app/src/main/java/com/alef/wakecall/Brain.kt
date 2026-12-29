package com.alef.wakecall

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** The manager's proactive jobs: plan the day, adjust pressure, weekly report. */
object Brain {
    /** Escape raw line breaks/tabs inside JSON strings and drop trailing commas — the usual reasons a model's JSON won't parse. */
    fun lenient(raw: String): String {
        val sb = StringBuilder(); var inStr = false; var esc = false
        for (ch in raw) {
            if (inStr) {
                when {
                    esc -> { sb.append(ch); esc = false }
                    ch == '\\' -> { sb.append(ch); esc = true }
                    ch == '"' -> { sb.append(ch); inStr = false }
                    ch == '\n' -> sb.append("\\n")
                    ch == '\r' -> {}
                    ch == '\t' -> sb.append(' ')
                    else -> sb.append(ch)
                }
            } else { if (ch == '"') inStr = true; sb.append(ch) }
        }
        return sb.toString().replace(Regex(",\\s*([}\\]])"), "$1")
    }

    private val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val full = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    fun pressureText(c: Context): String {
        val l = Prefs.promiseLog(c).takeLast(10)
        val kept = l.count { it == 'k' }
        val level = listOf("easy (he's keeping his word)", "normal", "TIGHT (he keeps breaking promises)")[Prefs.pressure(c)]
        return if (l.isEmpty()) "normal (no data yet)" else "$level — kept $kept of last ${l.length} commitments"
    }

    /** Once a day (after the wake-up call or the first call of the day): time-block today. Blocking — run off the main thread. */
    fun planDayIfNeeded(c: Context, force: Boolean = false) {
        val today = day.format(Date())
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (!force && (Prefs.dayPlanned(c) == today || h < 6 || h >= 21)) return
        if (Prefs.apiKey(c).isBlank()) return
        val system = """
You are Claude, Alef's behind-the-scenes manager. Plan HIS DAY TODAY like a real secretary. Return ONLY JSON:
{"blocks":["HH:mm-HH:mm what (concrete)"],
 "tasks":[{"t":"task","due":"yyyy-MM-dd HH:mm or yyyy-MM-dd","done":false}],
 "calls":[{"at":"HH:mm","why":"short reason"}],
 "plan":"2-3 short lines for the rest of the week",
 "moved":"one line for him if you had to cut or move something to protect exams, attendance or sleep, else omit"}
Rules:
- blocks: put his open tasks into TODAY FREE slots only (never during classes/shifts). Realistic sizes, breaks between, meals, nothing after 23:30. Most urgent deadlines first.
- tasks: the FULL task list (max 10). Break big or vague tasks ("study for MED305", "Hamasé release") into concrete next steps with their own due times; keep a short prefix so they stay grouped, e.g. "MED305 · review thyroid lectures". Keep done ones out.
- Follow MASTER PLAN and GOALS: the day's blocks serve the top goals first. Study blocks come from NEXT STUDY ITEMS in that order; a first pass takes ~${Prefs.studyMin(c)} min per lecture, a review half that; 1-2 lectures per block, then a break. Hamasé gets the time the master plan gives it.
- He focuses when not crushed and not lost in time: few clear blocks with exact times, never a wall of tasks.
- calls: today's calls (only inside allowed hours, never in class): for a STUDY block of 40+ min, a sparring call ~25 min into it with why "Spar: <lecture title>" (max 2 a day — it checks he started and quizzes him); for other important blocks a short check shortly after the start ("started the reel?"); plus one evening call to set tomorrow. Number of calls by PRESSURE: easy → 1-2, normal → 2-3, TIGHT → 3-4, and with TIGHT prefer sparring calls over "did you start?" checks.
- PROTECT HIM: if the day can't fit, cut by the master plan's DROP ORDER — never sleep, attendance or exam prep — and say what you cut in "moved".
- He gets each call as a TEXT first; she rings only if he ignores it for 10 minutes. So "why" is one short question to him ("Did you start the reel?"), except "Spar: <lecture>".
- Don't repeat calls already in PLANNED CALLS that start with "You asked:" or "Auto:".
- Write in English. JSON only. Never put a line break inside a string value — use \\n.
""".trim()
        val user = Manager.packet(c, Scheduler.MODE_PLANNED) + "\nPRESSURE: " + pressureText(c)
        val stamp = SimpleDateFormat("EEE HH:mm", Locale.US).format(Date())
        var lastErr = ""
        fun parse(r: String): JSONObject? {
            val i = r.indexOf('{'); val j = r.lastIndexOf('}')
            if (i < 0 || j <= i) { lastErr = "no JSON in reply (${r.take(60)})"; return null }
            val raw = r.substring(i, j + 1)
            return try { JSONObject(raw) } catch (_: Exception) {
                try { JSONObject(lenient(raw)) } catch (e: Exception) { lastErr = e.message?.take(80) ?: "bad JSON"; null }
            }
        }
        var r = Claude.chat(c, system, listOf("user" to user), 3000)
        if (r.startsWith("[ERROR]")) { Prefs.setPlanStatus(c, "failed $stamp: ${r.take(100)}"); return }
        var json = parse(r)
        if (json == null) {
            r = Claude.chat(c, system, listOf("user" to user, "assistant" to r.take(2500),
                "user" to "That wasn't complete valid JSON. Reply again with ONLY the JSON, shorter (max 8 blocks, 8 tasks)."), 3000)
            json = if (r.startsWith("[ERROR]")) null else parse(r)
        }
        if (json == null) { Prefs.setPlanStatus(c, "failed $stamp: $lastErr"); return }

        val blocks = json.optJSONArray("blocks")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } } ?: emptyList()
        val rest = json.optString("plan")
        if (blocks.isNotEmpty() || rest.isNotBlank())
            Prefs.setPlan(c, (if (blocks.isNotEmpty()) "Today:\n" + blocks.joinToString("\n") else "") +
                (if (rest.isNotBlank()) "\n" + rest else ""))
        json.optJSONArray("tasks")?.let { a ->
            if (a.length() > 0) {
                val out = JSONArray()
                for (i in 0 until minOf(a.length(), 10)) {
                    val t = a.optJSONObject(i) ?: continue
                    out.put(JSONObject().put("task", t.optString("t")).put("due", t.optString("due"))
                        .put("status", if (t.optBoolean("done")) "done" else "open"))
                }
                Prefs.setTasks(c, out.toString())
            }
        }
        json.optJSONArray("calls")?.let { a ->
            val now = System.currentTimeMillis()
            val mine = (0 until minOf(a.length(), 5)).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val t = try { full.parse("$today ${o.optString("at")}")?.time } catch (_: Exception) { null } ?: return@mapNotNull null
                if (t < now + 60_000) null else Scheduler.clampToWindow(c, t) to o.optString("why").take(80)
            }
            val keep = Prefs.plannedCalls(c).filter { Report.isProtected(it.second) && it.first > now }
            Prefs.setPlannedCalls(c, keep + mine)
            Scheduler.schedulePlanned(c)
        }
        json.optString("moved").takeIf { it.isNotBlank() }?.let { Prefs.setMoved(c, it) }
        Prefs.setDayPlanned(c, today)
        Mind.check(c)
        Prefs.setPlanStatus(c, "OK $stamp (${blocks.size} blocks)")
        Prefs.addNote(c, full.format(Date()) + ": Day planned (${blocks.size} blocks).")
        NotionSync.syncAsync(c)
    }

    /** Sunday: honest look at the week, written with the stronger model. Blocking. */
    fun weeklyReport(c: Context) {
        if (Prefs.apiKey(c).isBlank()) return
        val log = Prefs.callLog(c)
        val weekAgo = System.currentTimeMillis() - 7 * 86_400_000L
        val calls = (0 until log.length()).map { log.getJSONObject(it) }.filter { it.optLong("t") > weekAgo }
            .joinToString("\n") { "--- ${full.format(Date(it.optLong("t")))} (${it.optString("mode")}):\n" + it.optString("text").takeLast(700) }
        val system = """
You are Claude, Alef's manager. Write his WEEKLY REPORT from the data: plain text, max 220 words, no fluff, honest and specific.
Sections (one short paragraph or 2-4 bullets each):
1. What worked: when and how he actually got things done (times, conditions, evidence). Then kept vs broken: count his commitments and name them (on time / late / never).
2. Patterns: when he actually works, what he dodges, excuses that repeat, sleep (when he answered wake-ups, late-night calls).
3. What slipped and what's now at risk (deadlines, absences, exams).
4. Next week: 3 concrete changes to TACTICS (times, step sizes, methods that worked) — not stricter rules, not motivation.
""".trim()
        val user = Manager.packet(c, Scheduler.MODE_WEEK) + "\nPRESSURE: " + pressureText(c) +
            "\nALL NOTES:\n" + Prefs.notes(c).takeLast(6000) + "\nTHIS WEEK'S CALLS:\n" + calls.takeLast(14000)
        val r = Claude.chat(c, system, listOf("user" to user), 900, Claude.SMART)
            .let { if (it.startsWith("[ERROR]")) Claude.chat(c, system, listOf("user" to user.takeLast(9000)), 900) else it }
        if (r.startsWith("[ERROR]")) return
        Prefs.setWeekReport(c, SimpleDateFormat("EEE d MMM", Locale.US).format(Date()) + "\n" + r.trim())
        updateProfileIfDue(c, force = true)
        NotionSync.syncAsync(c)
    }

    /**
     * Long-term picture of him, for the voice and the manager: rewritten by Sonnet when missing,
     * older than 7 days, or forced by the weekly report. Blocking — run off the main thread.
     */
    fun updateProfileIfDue(c: Context, force: Boolean = false) {
        if (Prefs.apiKey(c).isBlank()) return
        val age = System.currentTimeMillis() - Prefs.profileAt(c)
        if (!force && Prefs.profile(c).isNotBlank() && age < 7 * 86_400_000L) return
        val log = Prefs.callLog(c)
        if (log.length() < 3 && !force) return  // not enough to go on yet
        val weekAgo = System.currentTimeMillis() - 7 * 86_400_000L
        val calls = (0 until log.length()).map { log.getJSONObject(it) }.filter { it.optLong("t") > weekAgo }
            .joinToString("\n") { "--- ${full.format(Date(it.optLong("t")))} (${it.optString("mode")}):\n" + it.optString("text").takeLast(500) }
        val system = """
You are Claude, Alef's manager. Rewrite the LONG-TERM PROFILE the voice agent reads before every call, so it treats him like someone who knows him, not a script.
Plain text, max 170 words, 6-9 short lines, each starting with a label:
- Right now: what dominates his life these weeks (exams, deadlines, projects) and his current load/stress.
- Works best when: conditions, times of day, kinds of push that actually got him moving (cite what happened).
- Dodges: what he avoids and the excuses that repeat.
- Responds badly to: approaches that made him shut down, get irritated or hang up.
- Mood lately: the pattern from the [mood: ...] tags, and when it dips.
- Sleep/energy: when he answers wake-ups, late nights.
- Cares about: what he brings up on his own (music, ideas, people) — things worth asking about.
- Be careful with: anything personal he's been going through, as one neutral line, no details.
Rules: NO numbers that change week to week (absence hours, lectures done, hours left, exam countdowns) — the voice gets those live, and stale ones mislead it. Only what the data shows — no guesses, no diagnoses, no labels for his personality. Keep what's in the OLD PROFILE that's still true; drop what's outdated. Written for the voice, in English, no markdown.
""".trim()
        val user = "OLD PROFILE:\n" + Prefs.profile(c).ifBlank { "(none)" } +
            "\n\nWEEKLY REPORT:\n" + Prefs.weekReport(c).ifBlank { "(none)" } +
            "\n\nPRESSURE: " + pressureText(c) +
            "\n\nNOTES (oldest first):\n" + Prefs.notes(c).takeLast(6000) +
            "\n\nGOALS:\n" + Study.goalsText(c) +
            "\n\nTHIS WEEK'S CALLS:\n" + calls.takeLast(10000)
        var r = Claude.chat(c, system, listOf("user" to user), 1000, Claude.SMART)
        if (r.startsWith("[ERROR]")) r = Claude.chat(c, system, listOf("user" to user.takeLast(8000)), 1000)
        var text = r.substringBefore(Claude.STOP_TAG).trim()
        // Cut off mid-line? Keep only the complete lines.
        if (r.contains(Claude.STOP_TAG) && text.contains("\n")) text = text.substringBeforeLast("\n").trim()
        if (r.startsWith("[ERROR]") || text.length < 40) return
        Prefs.setProfile(c, text)
    }
}
