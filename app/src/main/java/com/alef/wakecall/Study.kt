package com.alef.wakecall

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Study ledger: every lecture of the current committee (from the timetable) with a status,
 * plus goals and the master plan written by Claude chat. One picture every decision reads.
 *
 * Status: upcoming → attended | missed → studied → reviewed
 */
object Study {
    data class Lec(val key: String, val date: String, val time: String, val title: String, val status: String, val at: Long)

    private val full get() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    private val re = Regex("""^(\d{4}-\d{2}-\d{2})\s+(\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2})\s+(.+)$""")
    private val notLecture = Regex("shift|ebrişem|ebrisem|therapy|turkish|turk301|eng-301|eng 301|med307|elective|exam|advisor|career|kariyer|pbl|gölbaşı|golbasi|med321|research project",
        RegexOption.IGNORE_CASE)

    private fun isLecture(title: String) = title.contains("(") && !notLecture.containsMatchIn(title)

    /** The next exam in the timetable (start time + title), or null. */
    fun nextExam(c: Context): Pair<Long, String>? {
        val now = System.currentTimeMillis()
        return Schedule.datedLines(c).mapNotNull { l ->
            val m = re.find(l) ?: return@mapNotNull null
            if (!m.groupValues[4].contains("EXAM")) return@mapNotNull null
            val t = try { full.parse("${m.groupValues[1]} ${m.groupValues[2]}")!!.time } catch (_: Exception) { return@mapNotNull null }
            if (t > now) t to m.groupValues[4] else null
        }.minByOrNull { it.first }
    }

    private fun stored(c: Context): JSONObject = try { JSONObject(Prefs.ledger(c)) } catch (_: Exception) { JSONObject() }

    /** Lectures before the next exam, oldest first. */
    fun lectures(c: Context): List<Lec> {
        val exam = nextExam(c)?.first ?: Long.MAX_VALUE
        val now = System.currentTimeMillis()
        val st = stored(c)
        // Lectures from before the last committee exam are over and done.
        val from = Schedule.datedLines(c).mapNotNull { l ->
            val m = re.find(l) ?: return@mapNotNull null
            if (!m.groupValues[4].contains("COMMITTEE EXAM", ignoreCase = true)) return@mapNotNull null
            try { full.parse("${m.groupValues[1]} ${m.groupValues[2]}")!!.time } catch (_: Exception) { null }
        }.filter { it < now }.maxOrNull() ?: 0L
        return Schedule.datedLines(c).mapNotNull { l ->
            val m = re.find(l) ?: return@mapNotNull null
            val title = m.groupValues[4].trim()
            if (!isLecture(title)) return@mapNotNull null
            val key = "${m.groupValues[1]} ${m.groupValues[2]}"
            val at = try { full.parse(key)!!.time } catch (_: Exception) { return@mapNotNull null }
            if (at >= exam || at < from) return@mapNotNull null
            val def = if (at < now) "attended" else "upcoming"
            Lec(key, m.groupValues[1], m.groupValues[2], title, st.optString(key, def).ifBlank { def }, at)
        }.sortedBy { it.at }
    }

    fun set(c: Context, key: String, status: String) {
        val st = stored(c)
        st.put(key, status)
        Prefs.setLedger(c, st.toString())
        Widgets.refresh(c)
    }

    /** Mark lectures by part of the title and/or date ("yyyy-MM-dd"). Returns how many matched. */
    fun mark(c: Context, titlePart: String, date: String, status: String): Int {
        if (status !in listOf("missed", "attended", "studied", "reviewed", "upcoming")) return 0
        val hits = lectures(c).filter { l ->
            (titlePart.isBlank() || l.title.contains(titlePart, ignoreCase = true)) && (date.isBlank() || l.date == date)
        }
        if (titlePart.isBlank() && date.isBlank()) return 0
        hits.forEach { set(c, it.key, status) }
        return hits.size
    }

    /** Average minutes for a first pass of one lecture (learned from what he reports). */
    fun minutes(c: Context) = Prefs.studyMin(c)
    fun learn(c: Context, min: Int) {
        if (min !in 10..240) return
        Prefs.setStudyMin(c, ((Prefs.studyMin(c) * 2 + min) / 3.0).toInt())
    }

    private fun workLeft(l: Lec, m: Int) = when (l.status) {
        "reviewed" -> 0
        "studied" -> m / 2
        else -> m + m / 2   // first pass + one review
    }

    /** Free minutes from now until `until` (from the timetable's free slots). */
    private fun freeUntil(c: Context, until: Long): Int {
        var total = 0L
        for (d in 0..40) {
            val slots = Schedule.freeSlots(c, d)
            if (slots.isEmpty() && d > 0 && Schedule.blocks(c, d).isEmpty() && d > 35) break
            for ((a, b) in slots) {
                if (a >= until) return (total / 60_000).toInt()
                total += minOf(b, until) - a
            }
        }
        return (total / 60_000).toInt()
    }

    /** One honest line + numbers for the brain, the voice and the app. */
    fun summary(c: Context): String {
        val ls = lectures(c)
        if (ls.isEmpty()) return "No lectures in the timetable."
        val exam = nextExam(c)
        val m = minutes(c)
        val left = ls.sumOf { workLeft(it, m) }
        val goalDue = Prefs.goals(c).let { g ->
            (0 until g.length()).map { g.getJSONObject(it) }.firstOrNull { it.optString("kind") == "study" }?.optString("due")
        }
        val until = goalDue?.let { try { full.parse("$it 23:30")?.time } catch (_: Exception) { null } } ?: exam?.first ?: (System.currentTimeMillis() + 14 * 86_400_000L)
        val free = freeUntil(c, until)
        val usable = (free * 0.55).toInt()
        val verdict = when { left <= usable * 0.7 -> "on track"; left <= usable -> "TIGHT"; else -> "BEHIND — not enough time at this pace" }
        fun n(s: String) = ls.count { it.status == s }
        val days = ((until - System.currentTimeMillis()) / 86_400_000L).coerceAtLeast(0)
        return "${ls.size} lectures before ${exam?.second ?: "the exam"} — missed ${n("missed")}, attended not studied ${n("attended")}, " +
            "studied ${n("studied")}, reviewed ${n("reviewed")}, upcoming ${n("upcoming")}. " +
            "Work left ≈ ${left / 60} h (at ~$m min/lecture). Free until target (${days} days): ${free / 60} h, realistic ~${usable / 60} h → $verdict."
    }

    /** What to study next, in order: missed (oldest first), attended, then reviews. */
    fun next(c: Context, n: Int = 5): List<Lec> {
        val ls = lectures(c)
        val queue = ls.filter { it.status == "missed" } + ls.filter { it.status == "attended" } + ls.filter { it.status == "studied" }
        // Whatever today's plan names comes first, so the app and the plan never disagree.
        val plan = Prefs.plan(c).lowercase()
        fun inPlan(l: Lec) = l.title.substringBefore("(").trim().lowercase().split(" ")
            .filter { it.length > 3 }.take(2).let { w -> w.isNotEmpty() && w.all { plan.contains(it) } }
        return (queue.filter { inPlan(it) } + queue.filterNot { inPlan(it) }).take(n)
    }

    fun nextText(c: Context, n: Int = 5) = next(c, n).joinToString("\n") {
        val what = if (it.status == "studied") "review" else if (it.status == "missed") "catch up" else "study"
        "- $what: ${it.title} (${it.date.substring(5)})"
    }.ifBlank { "(nothing — all reviewed)" }

    fun goalsText(c: Context): String {
        val g = Prefs.goals(c)
        if (g.length() == 0) return "(none set)"
        return (0 until g.length()).map { g.getJSONObject(it) }.sortedBy { it.optInt("p", 3) }.joinToString("\n") {
            "P${it.optInt("p", 3)} ${it.optString("t")}" + (it.optString("due").takeIf { d -> d.isNotBlank() }?.let { d -> " — by $d" } ?: "")
        }
    }

    /** Compact ledger for the Notion state. */
    fun ledgerText(c: Context) = lectures(c).joinToString("\n") { "${it.date.substring(5)} ${it.time} ${it.title.take(60)} · ${it.status}" }

    /** Review JSON → ledger. */
    fun applyFrom(c: Context, json: JSONObject) {
        json.optJSONArray("lectures")?.let { a ->
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                mark(c, o.optString("title"), o.optString("date"), o.optString("status"))
            }
        }
        json.optInt("study_min", 0).takeIf { it > 0 }?.let { learn(c, it) }
    }
}
