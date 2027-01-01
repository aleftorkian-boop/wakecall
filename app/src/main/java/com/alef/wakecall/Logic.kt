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

    // ---------- which calls may ring (v13) ----------

    const val AFTER_TEXT = "(after text) "

    /** level: 0 = calls on, 1 = only wake-ups ring, 2 = nothing rings. */
    fun callBlocked(level: Int, wake: Boolean) = level >= 2 || (level == 1 && !wake)

    /**
     * Does this reason ring as an alarm? Only if it starts as one ("Wake-up: exam", "Wake me …"), or he asked for it himself and said wake.
     * A question like "Did you wake up at 08:30?" is just a text.
     */
    fun isWake(why: String): Boolean {
        val s = cleanReason(why)
        return Regex("^wake([- ]?up\\b|\\s+(me|him|alef)\\b|$)", RegexOption.IGNORE_CASE).containsMatchIn(s) ||
            (why.startsWith("You asked: ") && s.contains("wake", ignoreCase = true) && !s.trim().endsWith("?"))
    }

    /** "How are you?" — a friend's question: never rings, no tasks. */
    fun isPersonal(why: String) = Regex("^personal:|how are you|how do you feel|how are things with you", RegexOption.IGNORE_CASE).containsMatchIn(cleanReason(why))

    /** "Calls planned by Athena" off stops only calls she made up herself: his own requests, wake-ups and routine calls still ring. */
    fun ringsWhenPlannedOff(why: String) = why.startsWith("You asked: ") || isWake(why) ||
        why.contains(AFTER_TEXT.trim()) || why.contains("Evening review", ignoreCase = true)

    /** Calls that ring straight away instead of sending a text first. */
    fun ringsDirectly(why: String) = why.startsWith("You asked: ") || isWake(why) ||
        why.contains(AFTER_TEXT.trim()) || why.contains("(retry)") || why.contains("follow-up")

    private val WAKE_NAMED = Regex("""(?:wake[- ]?up(?:\s+(?:call|time))?:?(?:\s+(?:is|was))?\s+(?:moved|changed|set|shifted)\s+to|wake[- ]?up(?:\s+call)?(?:\s+(?:at|to))?|wake\s+(?:me|him|alef)(?:\s+up)?(?:\s+at)?)\s+""" +
        """([01]?\d|2[0-3])[:.]([0-5]\d)(?=\s*(?:$|[().,;]|today|tomorrow|daily|every))""", RegexOption.IGNORE_CASE)

    /**
     * "Wake-up: moved to 12:30" booked for 08:08 is a slip of the manager: the wake time in its own words wins.
     * Returns the minute of the day it should ring, or null when the booking is fine. "Wake-up: exam at 09:30" is left alone:
     * that is the time of the exam, not of the wake-up.
     */
    fun wakeTimeFix(why: String, bookedMin: Int): Int? {
        if (!isWake(why)) return null
        val named = WAKE_NAMED.findAll(why).map { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() }.toSet().singleOrNull() ?: return null
        val diff = kotlin.math.abs(named - bookedMin).let { minOf(it, 24 * 60 - it) }
        return if (diff > 5) named else null
    }

    // ---------- finished committees ----------

    /** When this committee's exam ended, or null if it hasn't. exams: end time and title of every exam in the timetable. */
    fun committeeEnded(committee: String, now: Long, exams: List<Pair<Long, String>>): Long? =
        if (committee.isBlank()) null else ofCommittee(committee, exams).filter { it < now }.maxOrNull()

    /** Another exam of the same committee is still ahead, so it is running (again). */
    fun committeeRunning(committee: String, now: Long, exams: List<Pair<Long, String>>) = committee.isNotBlank() && ofCommittee(committee, exams).any { it >= now }

    private fun ofCommittee(committee: String, exams: List<Pair<Long, String>>) =
        exams.filter { it.second.contains("committee exam", ignoreCase = true) && it.second.contains(committee, ignoreCase = true) }.map { it.first }

    /** Does this absence still count? Not once its committee is over; if the same code runs again, only what came after. */
    fun absenceCounts(at: Long, closedAt: Long?, running: Boolean) = closedAt == null || (running && at > closedAt)

    fun cleanReason(why: String): String {
        var s = why.trim()
        val marks = listOf("You asked:", "Auto:", AFTER_TEXT.trim(), "(retry)")
        while (true) { val m = marks.firstOrNull { s.startsWith(it) } ?: return s; s = s.removePrefix(m).trim() }
    }

    /** What the text message says for a call reason. */
    fun nudgeText(why: String): String {
        val s = cleanReason(why).let { if (it.startsWith("Personal:", ignoreCase = true)) it.substring(9).trim() else it }
        if (s.startsWith("Spar:", ignoreCase = true)) {
            val topic = s.substringAfter(":").trim()
            return "Three quick questions${if (topic.isBlank()) "" else " on $topic"}? Tap to start."
        }
        return s.ifBlank { "What are you on right now?" }.replaceFirstChar { it.uppercase() }
    }

    // ---------- days, times and names in a command (v13) ----------

    private val DAY_NAMES = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat")

    /** "today", "tomorrow", "Thu", "Thursday" → days from now (0-7). todayDow: 0 = Sunday. Unknown or empty = null. */
    fun dayOffset(day: String, todayDow: Int): Int? {
        val d = day.trim().lowercase(Locale.US)
        if (d.startsWith("today") || d.startsWith("tonight") || d == "now") return 0
        if (d.startsWith("tomorrow")) return 1
        if (d.length < 3) return null
        val i = DAY_NAMES.indexOf(d.take(3))
        return if (i < 0) null else (i - todayDow + 7) % 7
    }

    /** "14:00", "9.30", "19" → minute of the day. */
    fun minute(time: String): Int? {
        val m = Regex("""^\s*(\d{1,2})(?:[:.](\d{2}))?\s*(am|pm)?\s*$""", RegexOption.IGNORE_CASE).find(time) ?: return null
        var h = m.groupValues[1].toInt(); val min = m.groupValues[2].ifBlank { "0" }.toInt()
        when (m.groupValues[3].lowercase(Locale.US)) { "pm" -> if (h < 12) h += 12; "am" -> if (h == 12) h = 0 }
        return if (h in 0..23 && min in 0..59) h * 60 + min else null
    }

    /** Words Gemma or he uses instead of a clock time. */
    fun partOfDay(t: String): Int? = when {
        t.contains("morning", true) -> 9 * 60; t.contains("noon", true) && !t.contains("after", true) -> 12 * 60
        t.contains("afternoon", true) -> 15 * 60; t.contains("evening", true) || t.contains("tonight", true) -> 19 * 60
        t.contains("midnight", true) -> 23 * 60 + 59; else -> null }

    /** "at 5" means 17:00, not five in the morning, unless he says so. said = his own words. */
    fun humanTime(time: String, said: String): Int? {
        val m = minute(time) ?: return partOfDay(time)
        if (said.contains("midnight", true) && m == 0) return 23 * 60 + 59
        if (m >= 8 * 60 || Regex("\\bam\\b|a\\.m|morning|night|\\b0\\d[:.]", RegexOption.IGNORE_CASE).containsMatchIn(said)) return m
        return if (m >= 60) m + 12 * 60 else m
    }

    /** Plain requests the app understands without any AI: {"do":…} fields, or null. */
    fun quick(text: String): Map<String, String>? {
        val t = text.lowercase(Locale.US).trim().trimEnd('.', '!', '?', ' ')
        if (Regex("^(hi|hello|hey|hey athena|hi athena|salam|selam|سلام|merhaba)$").matches(t)) return mapOf("do" to "hi")
        if (Regex("^(what('?s| is)? (should i do |do i do )?(right )?(now|next)|what now)$").matches(t)) return mapOf("do" to "now")
        if (Regex("(stop|no more|cancel)( all)?( the)?( calls| calling( me)?)$").containsMatchIn(t) && t.length < 40) return mapOf("do" to "stop_calls")
        val day = Regex("\\b(today|tonight|tomorrow|mon(day)?|tue(sday)?|wed(nesday)?|thu(rsday)?|fri(day)?|sat(urday)?|sun(day)?)\\b").find(t)?.value
        val time = Regex("\\b(\\d{1,2}[:.]\\d{2}|\\d{1,2} ?(am|pm))\\b").find(t)?.value ?: Regex("\\bat (\\d{1,2})\\b").find(t)?.groupValues?.get(1)
        if (Regex("^(am i|will i be|are we|when am i) (free|busy)").containsMatchIn(t))
            return mapOf("do" to "free", "day" to (day ?: "today"), "time" to (time ?: listOf("morning", "afternoon", "evening", "tonight").firstOrNull { t.contains(it) } ?: ""))
        if (day != null && t.length < 45 && Regex("^(what('?s| is| do i have)?|whats|my|show( me)?)\\b.*\\b(plan|schedule|on|have|doing)\\b|^(today|tomorrow)$").containsMatchIn(t)) return mapOf("do" to "day", "day" to day)
        return null
    }

    private val COMMON = setOf("the", "and", "for", "with", "move", "task", "block", "today", "tomorrow", "from", "finish", "done", "add", "set")
    private fun keyWords(s: String) = words(s) - COMMON

    /** Which item he means. Needs at least half of his words to match, and one clear winner. null = ask him. */
    fun match(said: String, items: List<String>): Int? {
        val w = keyWords(said)
        if (w.isEmpty()) return null
        val score = items.map { it2 -> val iw = keyWords(it2)
            w.count { a -> iw.any { b -> a == b || (a.length >= 5 && b.length >= 5 && (a.startsWith(b.take(5)))) } }.toDouble() / w.size }
        val best = score.maxOrNull() ?: return null
        if (best < 0.5 || score.count { it == best } != 1) return null
        return score.indexOf(best)
    }

    /** Did HE say something, or did the microphone only pick up her own sentence? */
    fun heardHim(heard: String, herLine: String): Boolean {
        fun w(s: String) = s.lowercase(Locale.US).split(Regex("[^\\p{L}\\p{N}']+")).filter { it.isNotBlank() }
        val h = w(heard)
        if (h.isEmpty()) return false
        if (h.size < 3) return true // "yes", "not yet"
        return h.joinToString(" ") !in w(herLine).joinToString(" ")
    }

    // ---------- she drifts into another language (v13) ----------

    private val FOREIGN = setOf("ich", "und", "nicht", "ist", "das", "wir", "jetzt", "bitte", "aber", "du", "dein", "heute", "bir", "için", "değil",
        "şimdi", "bugün", "ve", "ama", "não", "você", "que", "hoje", "para", "pero", "ahora", "est", "vous", "pas", "maintenant")

    /** Only for English: clearly another script, or several everyday words of another language in one turn. */
    fun wrongLanguage(said: String, lang: String): Boolean {
        if (!lang.startsWith("en")) return false
        val letters = said.count { it.isLetter() }
        if (letters < 12) return false
        if (said.count { it.isLetter() && it.code > 0x24F } * 3 > letters) return true
        return said.lowercase(Locale.US).split(Regex("[^\\p{L}]+")).filter { it in FOREIGN }.toSet().size >= 3
    }

    fun asksForLanguage(said: String) = Regex("persian|farsi|turkish|german|english|فارسی|ترکی|انگلیسی|türkçe|ingilizce", RegexOption.IGNORE_CASE).containsMatchIn(said)

    // ---------- wake-up lines without internet (v13) ----------

    /** Facts and one tiny step, no insults. Recorded in her voice while there is internet. */
    val WAKE_LINES = listOf(
        "Alef. It's morning. Feet on the floor, now. That's the whole job for the next ten seconds.",
        "Alef, get up. Sit up first, then stand. Don't think about the day yet.",
        "Last night you had a plan, Alef. Get up and make it happen.",
        "Alef. Five more minutes turns into an hour. You know this one. Up.",
        "Stand up, Alef. Light on, water on your face. Then you can complain.",
        "I'm not going away, Alef. Hold my picture for three seconds once you're standing.",
        "Alef, are your feet on the floor? No? Then that's the next move.",
        "The bed wins or the day wins. Pick one, Alef. Up.",
        "Alef. Curtains open, window open. Go.",
        "This is the hard part, and it takes thirty seconds. Stand up, Alef.",
        "Alef, every minute in bed now comes out of your evening. Get up.",
        "No internet, no conversation. Just me, repeating myself. Get up, Alef.",
        "Good morning, Alef. Walk to the sink. Take the phone with you.",
        "Alef. You are awake enough to hear this, so you are awake enough to stand.",
    )

    /** The line about this one morning, or "" when nothing is fixed. */
    fun wakeLineFor(dayName: String, firstTitle: String, firstMin: Int?): String {
        if (firstMin == null || firstTitle.isBlank()) return ""
        val title = firstTitle.replace(Regex("[^\\p{L}\\p{N} ':,-]"), " ").replace(Regex("\\s+"), " ").trim().take(50)
        return "Alef, it's $dayName. ${title.ifBlank { "Your first thing" }} starts at ${firstMin / 60}:${"%02d".format(Locale.US, firstMin % 60)}. Feet on the floor, now."
    }
}
