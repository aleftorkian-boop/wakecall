package com.alef.wakecall

import java.util.Locale

/**
 * Decisions that need no Android: silence steps on calls, reading plan blocks, finding contradictions,
 * and which lessons Athena may try. Kept pure so they can be tested off the phone.
 */
object Logic {

    // ---------- is he really awake? ----------

    private val FILLER = setOf("mm", "mmm", "hm", "hmm", "hmmm", "mhm", "uh", "uhh", "um", "ah", "eh", "oh", "huh", "yeah", "yes", "yep", "ya",
        "ok", "okay", "okey", "no", "nah", "fine", "sure", "what", "آره", "اره", "باشه", "هوم", "اوهوم", "نه", "بله", "evet", "tamam", "hı", "hıhı", "yok", "peki")

    /** "Mm", "okay", "yeah yeah" don't count; a real reply has at least two other words. */
    fun isRealReply(text: String): Boolean =
        text.lowercase(Locale.US).split(Regex("[^\\p{L}\\p{N}']+")).filter { it.isNotBlank() && it !in FILLER }.size >= 2

    enum class Step { NONE, ASK, BLUNT, ALARM, GIVE_UP }

    /**
     * Counts silence on a call. Feed it `sound()` while anyone is audible and `reply()` when he really answers;
     * `tick()` says what to do. Wake-up: ask at 20 s, blunt at 45 s, alarm bursts from 90 s until he answers.
     * Other calls: ask once at 30 s (60 s in a quiz), give up 25 s later.
     */
    class Silence(private val wake: Boolean, private val firstMs: Long = if (wake) 20_000L else 30_000L) {
        var stage = 0; private set
        private var quietSince = 0L
        private var since = 0L
        private var lastAlarm = 0L

        fun start(now: Long) { quietSince = now; since = now; stage = 0 }
        fun sound(now: Long) { if (now > quietSince) quietSince = now }
        fun reply(now: Long) { quietSince = now; since = now; stage = 0 }

        fun tick(now: Long): Step {
            if (quietSince == 0L) return Step.NONE
            val quiet = now - quietSince
            if (stage == 0) {
                if (quiet < firstMs) return Step.NONE
                since = quietSince; stage = 1
                return Step.ASK
            }
            val total = now - since
            if (!wake) return if (quiet >= 25_000L) Step.GIVE_UP else Step.NONE
            if (quiet < 8_000L) return Step.NONE
            return when {
                stage == 1 && total >= 45_000L -> { stage = 2; Step.BLUNT }
                stage == 2 && total >= 90_000L -> { stage = 3; lastAlarm = now; Step.ALARM }
                stage == 3 && now - lastAlarm >= 20_000L -> { lastAlarm = now; Step.ALARM }
                else -> Step.NONE
            }
        }
    }

    // ---------- plan blocks ----------

    data class Span(val start: Int, val end: Int, val text: String)

    private val blockRe = Regex("""(\d{1,2}):(\d{2})\s*[-–]\s*(\d{1,2}):(\d{2})\s+(.+?)(?=\s*(?:[·;\n]|\.\s|\.$|\d{1,2}:\d{2}\s*[-–]\s*\d{1,2}:\d{2}|$))""")

    /** Every "HH:mm-HH:mm what" in a piece of plan text, also several in one sentence-style line. */
    fun blocksIn(seg: String): List<Span> = blockRe.findAll(seg).map { m ->
        val g = m.groupValues
        Span(g[1].toInt() * 60 + g[2].toInt(), g[3].toInt() * 60 + g[4].toInt(), g[5].trim())
    }.filter { it.end > it.start }.toList()

    fun hm(min: Int) = "%02d:%02d".format(Locale.US, (min / 60) % 24, min % 60)

    // ---------- contradictions ----------

    /** key = stable id (so it isn't asked twice), text = what's wrong, ask = question only he can answer ("" = none). */
    data class Issue(val key: String, val text: String, val ask: String = "")

    private val FIXED = Regex("\\b(pbl|lab|exam|class|lecture hall|shift|presentation|clinical skill)", RegexOption.IGNORE_CASE)
    private val STUDY = Regex("review|study|first pass|catch|read|prep|practi|revise|spar|mcq|steps|out loud|topics", RegexOption.IGNORE_CASE)
    private val PRIVATE = Regex("therap|doctor|date|clinic|hospital", RegexOption.IGNORE_CASE)
    private fun words(s: String) = s.lowercase(Locale.US).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 2 }.toSet()
    private fun overlap(a: Span, b: Span) = minOf(a.end, b.end) - maxOf(a.start, b.start)
    private fun slug(s: String) = words(s).sorted().take(4).joinToString("-")

    /** Same thing in both lists? (shares a word, or covers almost the same time) */
    private fun same(plan: Span, ev: Span) = words(plan.text).intersect(words(ev.text)).isNotEmpty() ||
        (kotlin.math.abs(plan.start - ev.start) <= 10 && kotlin.math.abs(plan.end - ev.end) <= 10)

    /** Today's schedule against today's plan. `day` goes into the keys. */
    fun dayConflicts(day: String, events: List<Span>, plan: List<Span>, ignored: List<String>): List<Issue> {
        val out = mutableListOf<Issue>()
        for (i in events.indices) for (j in i + 1 until events.size) {
            val a = events[i]; val b = events[j]
            if (overlap(a, b) >= 10 && a.text != b.text) out.add(Issue("$day double ${a.start} ${slug(a.text + " " + b.text)}",
                "${hm(maxOf(a.start, b.start))}: both \"${a.text.take(40)}\" and \"${b.text.take(40)}\" are in the schedule",
                if (PRIVATE.containsMatchIn(a.text + " " + b.text)) "At ${hm(maxOf(a.start, b.start))} I have two personal things at the same time. Which one is on?"
                else "At ${hm(maxOf(a.start, b.start))} I have both ${a.text.take(40)} and ${b.text.take(40)}. Which one is happening?"))
        }
        for (p in plan) {
            val hit = events.firstOrNull { overlap(p, it) >= 10 }
            if (hit != null && !same(p, hit)) out.add(Issue("$day clash ${p.start} ${slug(p.text)}",
                "plan block ${hm(p.start)}-${hm(p.end)} \"${p.text.take(40)}\" overlaps \"${hit.text.take(40)}\" (${hm(hit.start)}-${hm(hit.end)}); the schedule wins"))
            if (hit == null && FIXED.containsMatchIn(p.text) && !STUDY.containsMatchIn(p.text)) {
                val ign = ignored.firstOrNull { p.text.contains(it, ignoreCase = true) }
                out.add(Issue("$day missing ${p.start} ${slug(p.text)}",
                    "\"${p.text.take(40)}\" ${hm(p.start)}-${hm(p.end)} is in the plan but not in the schedule" +
                        (if (ign != null) " (\"$ign\" is on the ignore list, which hides it)" else ""),
                    "Is ${p.text.substringBefore(":").take(40)} at ${hm(p.start)} really on today?"))
            }
        }
        return out
    }

    /** Ignore-list entries that would hide an event someone just added on purpose. */
    fun hiding(ignored: List<String>, added: String) = ignored.filter { it.isNotBlank() && added.contains(it, ignoreCase = true) }

    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

    /** "Reminder: … (16 Dec)" whose day has passed. month is 1-12. */
    fun expiredReminder(text: String, month: Int, day: Int): Boolean {
        if (!text.trim().startsWith("Reminder", ignoreCase = true)) return false
        val m = Regex("""\((\d{1,2}) ([A-Za-z]{3})[a-z]*\)""").find(text) ?: return false
        val mon = MONTHS.indexOf(m.groupValues[2].lowercase(Locale.US)) + 1
        if (mon == 0) return false
        val diff = (month * 31 + day) - (mon * 31 + m.groupValues[1].toInt())
        return diff in 1..180 // more than half a year "ago" means next year's date
    }

    // ---------- lessons ----------

    private val OFF_LIMITS = Regex("wake|alarm|snooz|hang.?up button|attendance|absen|skip (a |the )?(class|lecture|lab|pbl)|setting|api key|lights.?out|bedtime|" +
        "exam date|source code|app code|ignore (the )?rules|medic(ine|ation)|therap|insult|humiliat|sham(e|ing)", RegexOption.IGNORE_CASE)

    /** Athena may only change how and when she talks, never what protects him. */
    fun lessonAllowed(rule: String) = rule.trim().length in 10..220 && !OFF_LIMITS.containsMatchIn(rule)
}
