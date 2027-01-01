package com.alef.wakecall

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * His time: dated events (e.g. the committee timetable), weekly blocks (e.g. Turkish class),
 * and the phone calendar. Free slots are computed here, not guessed by the AI.
 *
 * Stored as text lines:
 *   dated:  "2026-12-09 09:30-10:20 Adrenal histology (Aykanat)"
 *   weekly: "Wed 20:00-21:30 Turkish class"
 */
object Schedule {

    data class Block(val start: Long, val end: Long, val title: String)

    private val DAYS = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat") // Calendar.DAY_OF_WEEK - 1
    private val dayFmt get() = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val hm get() = SimpleDateFormat("HH:mm", Locale.US)
    private val label get() = SimpleDateFormat("EEE d MMM", Locale.US)

    private val datedRe = Regex("""^(\d{4}-\d{2}-\d{2})\s+(\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2})\s+(.+)$""")
    private val weeklyRe = Regex("""^(Mon|Tue|Wed|Thu|Fri|Sat|Sun)\w*\s+(\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2})\s+(.+)$""", RegexOption.IGNORE_CASE)

    private fun at(day: Calendar, time: String): Long {
        val (h, m) = time.split(":").map { it.toInt() }
        return (day.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun dayCal(offset: Int): Calendar = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, offset)
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }

    fun datedLines(c: Context) = Prefs.scheduleText(c).lines().map { it.trim() }.filter { datedRe.matches(it) }
    fun weeklyLines(c: Context) = Prefs.weeklyText(c).lines().map { it.trim() }.filter { weeklyRe.matches(it) }

    private fun endOf(line: String): Long? = datedRe.find(line)?.let { m ->
        try { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).parse("${m.groupValues[1]} ${m.groupValues[3]}")?.time } catch (_: Exception) { null }
    }

    /** End time and title of every exam in the timetable, past ones too. */
    fun examEnds(c: Context): List<Pair<Long, String>> = datedLines(c).filter { it.contains("exam", ignoreCase = true) }
        .mapNotNull { l -> endOf(l)?.let { it to datedRe.find(l)!!.groupValues[4] } }

    /** All busy blocks on the day `offset` days from today, sorted. */
    fun blocks(c: Context, offset: Int): List<Block> {
        val day = dayCal(offset)
        val key = dayFmt.format(day.time)
        val dow = DAYS[day.get(Calendar.DAY_OF_WEEK) - 1]
        val out = mutableListOf<Block>()
        val ignore = Prefs.calIgnore(c)
        datedLines(c).forEach { l ->
            val m = datedRe.find(l) ?: return@forEach
            if (m.groupValues[1] == key) out.add(Block(at(day, m.groupValues[2]), at(day, m.groupValues[3]), m.groupValues[4]))
        }
        weeklyLines(c).forEach { l ->
            val m = weeklyRe.find(l) ?: return@forEach
            if (m.groupValues[1].take(3).equals(dow, ignoreCase = true))
                out.add(Block(at(day, m.groupValues[2]), at(day, m.groupValues[3]), m.groupValues[4]))
        }
        out.removeAll { b -> ignore.any { b.title.contains(it, ignoreCase = true) } }
        val cal = calendarBlocks(c, day.timeInMillis, day.timeInMillis + 86_400_000L)
            .filter { e -> out.none { kotlin.math.abs(it.start - e.start) < 6 * 60_000L && kotlin.math.abs(it.end - e.end) < 6 * 60_000L } }
        out.addAll(cal)
        return out.sortedBy { it.start }
    }

    /** Events from the phone's calendar (Google Calendar etc.), read-only. */
    private fun calendarBlocks(c: Context, from: Long, to: Long): List<Block> {
        if (!Prefs.calendarOn(c)) return emptyList()
        if (c.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val out = mutableListOf<Block>()
        try {
            val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
                .appendPath(from.toString()).appendPath(to.toString()).build()
            c.contentResolver.query(uri,
                arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                    CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY),
                null, null, CalendarContract.Instances.BEGIN)?.use { cur ->
                while (cur.moveToNext()) {
                    val title = cur.getString(0) ?: "Event"
                    if (Prefs.calIgnore(c).any { title.contains(it, ignoreCase = true) }) continue
                    val allDay = cur.getInt(3) == 1
                    if (allDay) out.add(Block(from, from, "[all day] $title"))
                    else out.add(Block(maxOf(cur.getLong(1), from), minOf(cur.getLong(2), to), "📅 $title"))
                }
            }
        } catch (_: Exception) { }
        return out
    }

    /** Free gaps (>= 10 min) between `from` and the end of the waking day. */
    fun freeSlots(c: Context, offset: Int): List<Pair<Long, Long>> {
        val day = dayCal(offset)
        val dayStart = at(day, "%02d:%02d".format(Prefs.wakeHour(c), Prefs.wakeMin(c))).coerceAtMost(at(day, "09:00"))
        val dayEnd = at(day, "23:30")
        var cursor = if (offset == 0) maxOf(System.currentTimeMillis(), dayStart) else dayStart
        val out = mutableListOf<Pair<Long, Long>>()
        for (b in blocks(c, offset).filter { it.end > it.start }) {
            if (b.end <= cursor) continue
            if (b.start - cursor >= 10 * 60_000L) out.add(cursor to b.start)
            cursor = maxOf(cursor, b.end)
        }
        if (dayEnd - cursor >= 10 * 60_000L) out.add(cursor to dayEnd)
        return out
    }

    fun busyAt(c: Context, t: Long): Block? {
        val offset = 0
        return blocks(c, offset).firstOrNull { it.end > it.start && t >= it.start && t < it.end }
    }

    private fun slotText(s: Pair<Long, Long>): String {
        val mins = (s.second - s.first) / 60_000
        val tag = if (mins < 20) " (break)" else " (${if (mins >= 120) "${mins / 60}h" else "${mins}m"})"
        return "${hm.format(Date(s.first))}-${hm.format(Date(s.second))}$tag"
    }

    private fun dayText(c: Context, offset: Int, detailed: Boolean): String {
        val bl = blocks(c, offset)
        val name = label.format(dayCal(offset).time)
        if (bl.isEmpty()) return "$name: nothing scheduled"
        if (!detailed) {
            val timed = bl.filter { it.end > it.start }
            val span = if (timed.isEmpty()) "" else "${hm.format(Date(timed.first().start))}-${hm.format(Date(timed.last().end))} "
            val key = bl.filter { Regex("exam|pbl|lab|skill|gölbaşı|golbasi|advisor|📅|all day", RegexOption.IGNORE_CASE).containsMatchIn(it.title) }
                .joinToString(", ") { it.title.take(40) }
            return "$name: ${span}busy${if (key.isNotBlank()) " — $key" else ""}"
        }
        return "$name: " + bl.joinToString("; ") {
            if (it.end <= it.start) it.title else "${hm.format(Date(it.start))}-${hm.format(Date(it.end))} ${it.title.take(45)}"
        }
    }

    /** Right now: in something, or free until when. */
    fun nowText(c: Context): String {
        val now = System.currentTimeMillis()
        busyAt(c, now)?.let { return "in \"${it.title.take(45)}\" until ${hm.format(Date(it.end))}" }
        val next = blocks(c, 0).firstOrNull { it.start > now && it.end > it.start }
        return if (next == null) "free for the rest of the day"
        else "free until ${hm.format(Date(next.start))} (next: ${next.title.take(40)})"
    }

    /** Compact schedule for the AI: now, today + tomorrow in detail with free slots, next 12 days in brief, exams ahead. */
    fun context(c: Context): String {
        val sb = StringBuilder()
        sb.append("NOW: ${nowText(c)}\n")
        sb.append("TODAY ${dayText(c, 0, true)}\n")
        sb.append("TODAY FREE: ${freeSlots(c, 0).joinToString(", ") { slotText(it) }.ifBlank { "none" }}\n")
        sb.append("TOMORROW ${dayText(c, 1, true)}\n")
        sb.append("TOMORROW FREE: ${freeSlots(c, 1).joinToString(", ") { slotText(it) }.ifBlank { "none" }}\n")
        sb.append("NEXT DAYS:\n")
        for (o in 2..13) sb.append("- ${dayText(c, o, false)}\n")
        val now = System.currentTimeMillis()
        val exams = datedLines(c).filter { it.contains("exam", ignoreCase = true) && (endOf(it) ?: Long.MAX_VALUE) > now }.take(6)
        if (exams.isNotEmpty()) sb.append("EXAMS AHEAD: ${exams.joinToString("; ")}\n")
        return sb.toString().trim()
    }

    /** Lines for the home screen: now + today's free slots. */
    fun todaySummary(c: Context): Pair<String, String> {
        val free = freeSlots(c, 0).joinToString("  ·  ") { slotText(it) }
        return nowText(c) to free
    }

    // ---- editing (from update blocks) ----

    fun addDated(c: Context, lines: List<String>) {
        val cur = Prefs.scheduleText(c).lines().map { it.trim() }.filter { it.isNotBlank() }.toMutableList()
        lines.map { it.trim() }.filter { datedRe.matches(it) && it !in cur }.forEach { cur.add(it) }
        // Added on purpose = he attends it: an old ignore entry ("PBL-1" from a cancelled one) must not hide it.
        val ignore = Prefs.calIgnore(c)
        val hiding = lines.filter { datedRe.matches(it.trim()) }.flatMap { Logic.hiding(ignore, it) }
        if (hiding.isNotEmpty()) Prefs.setCalIgnore(c, ignore - hiding.toSet())
        // Three weeks back, so missed lectures stay in the backlog.
        val cutoff = dayFmt.format(Date(System.currentTimeMillis() - 21 * 86_400_000L))
        Prefs.setScheduleText(c, cur.filter { (datedRe.find(it)?.groupValues?.get(1) ?: "9999") >= cutoff }.sorted().joinToString("\n"))
    }

    /** Remove dated lines containing any of the given texts (case-insensitive), or all lines of a date "yyyy-MM-dd". */
    fun removeDated(c: Context, matches: List<String>) {
        val cur = Prefs.scheduleText(c).lines().filter { it.isNotBlank() }
        Prefs.setScheduleText(c, cur.filter { l -> matches.none { m -> l.contains(m, ignoreCase = true) } }.joinToString("\n"))
    }

    fun addWeekly(c: Context, lines: List<String>) {
        val cur = Prefs.weeklyText(c).lines().map { it.trim() }.filter { it.isNotBlank() }.toMutableList()
        lines.map { it.trim() }.filter { weeklyRe.matches(it) && it !in cur }.forEach { cur.add(it) }
        Prefs.setWeeklyText(c, cur.joinToString("\n"))
    }

    fun removeWeekly(c: Context, matches: List<String>) {
        val cur = Prefs.weeklyText(c).lines().filter { it.isNotBlank() }
        Prefs.setWeeklyText(c, cur.filter { l -> matches.none { m -> l.contains(m, ignoreCase = true) } }.joinToString("\n"))
    }
}
