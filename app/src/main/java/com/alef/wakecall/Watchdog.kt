package com.alef.wakecall

import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Watches phone use (on the phone only, nothing leaves it except the summary in the report)
 * and surprise-calls him when he drifts:
 *  - during a work/study block of today's plan, too many minutes on distracting apps
 *  - after lights-out, still on the phone
 */
object Watchdog {
    const val MODE = "watchdog"
    const val TAG = "Watchdog: "
    private const val REQ = 8
    private const val TICK_MS = 10 * 60_000L

    val APPS = linkedMapOf(
        "com.instagram.android" to "Instagram",
        "com.instagram.barcelona" to "Threads",
        "com.zhiliaoapp.musically" to "TikTok",
        "com.ss.android.ugc.trill" to "TikTok",
        "com.google.android.youtube" to "YouTube",
        "com.google.android.apps.youtube.music" to "YouTube Music",
        "com.twitter.android" to "X",
        "com.reddit.frontpage" to "Reddit",
        "com.snapchat.android" to "Snapchat",
        "com.facebook.katana" to "Facebook",
        "com.netflix.mediaclient" to "Netflix",
        "org.telegram.messenger" to "Telegram",
        "org.telegram.plus" to "Telegram",
        "com.pinterest" to "Pinterest",
        "tv.twitch.android.app" to "Twitch",
    )

    /** Non-distracting apps that may be named; anything else is reported only as "other apps". */
    private val NAMED = mapOf(
        "com.anthropic.claude" to "Claude",
        "com.openai.chatgpt" to "ChatGPT",
        "com.google.android.apps.bard" to "Gemini",
        "com.google.android.googlequicksearchbox" to "Google",
        "com.android.chrome" to "Chrome",
        "com.sec.android.app.sbrowser" to "Samsung Internet",
        "com.whatsapp" to "WhatsApp",
    )
    private fun label(p: String) = APPS[p] ?: NAMED[p]
    private val SAFE_LABELS get() = (APPS.values + NAMED.values).map { it.lowercase() }.toSet()

    /** One-time scrub: older notes stored raw package names. Keep known names, fold the rest into "other apps". */
    fun scrubNotes(c: Context) {
        if (Prefs.flag(c, "notesScrubbed10")) return
        val safe = SAFE_LABELS
        val fixed = Prefs.notes(c).lines().joinToString("\n") { line ->
            if (!line.contains("Surprise call")) line
            else Regex("""\(([^()]*\d+m[^()]*)\)""").replace(line) { m ->
                var other = 0
                val kept = m.groupValues[1].split(", ").mapNotNull { part ->
                    val mm = Regex("""^(.*) (\d+)m$""").find(part.trim())
                    when {
                        mm == null -> null
                        mm.groupValues[1].lowercase() in safe -> part.trim()
                        else -> { other += mm.groupValues[2].toInt(); null }
                    }
                }
                "(" + (kept + if (other > 0) listOf("other apps ${other}m") else emptyList()).joinToString(", ").ifBlank { "apps hidden" } + ")"
            }
        }
        Prefs.setNotesRaw(c, fixed)
        Prefs.setFlag(c, "notesScrubbed10")
    }

    /** Blocks where phone use is expected or that aren't work. */
    private val NOT_WATCHED = Regex(
        "shift|ebri[sş]em|class|lecture at|break|lunch|dinner|breakfast|meal|eat|rest|sleep|nap|free|commute|gym|walk|" +
            "shower|instagram|stories|story|reel|insta|wind down|lights|family|call |friends|prayer|namaz",
        RegexOption.IGNORE_CASE)

    private val hm = SimpleDateFormat("HH:mm", Locale.US)
    private val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    fun hasAccess(c: Context): Boolean {
        val ops = c.getSystemService(AppOpsManager::class.java)
        val m = if (Build.VERSION.SDK_INT >= 29)
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        else @Suppress("DEPRECATION") ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        return m == AppOpsManager.MODE_ALLOWED
    }

    private fun pi(c: Context) = PendingIntent.getBroadcast(
        c, REQ, Intent(c, AlarmReceiver::class.java).putExtra("mode", MODE),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun schedule(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        if (!(Prefs.watchOn(c) || Prefs.nightWatchOn(c)) || !hasAccess(c)) { am.cancel(pi(c)); return }
        val at = System.currentTimeMillis() + TICK_MS
        // Exact, so Samsung doesn't defer it for half an hour.
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c))
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c))
        } catch (_: SecurityException) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c)) }
    }

    /** Foreground minutes per package between start and end. */
    fun usage(c: Context, start: Long, end: Long): Map<String, Long> {
        if (!hasAccess(c) || end <= start) return emptyMap()
        val um = c.getSystemService(UsageStatsManager::class.java)
        val ev = try { um.queryEvents(start - 3 * 3_600_000L, end) } catch (_: Exception) { return emptyMap() }
        val open = HashMap<String, Long>()
        val total = HashMap<String, Long>()
        val e = UsageEvents.Event()
        var screenOffAt = -1L
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e)
            val t = e.timeStamp
            when (e.eventType) {
                1 -> open[e.packageName] = t                          // ACTIVITY_RESUMED
                2, 23 -> open.remove(e.packageName)?.let { s ->        // ACTIVITY_PAUSED / STOPPED
                    val a = maxOf(s, start); val b = minOf(t, end)
                    if (b > a) total[e.packageName] = (total[e.packageName] ?: 0L) + (b - a)
                }
                16 -> { // SCREEN_NON_INTERACTIVE: close everything open
                    screenOffAt = t
                    open.forEach { (p, s) -> val a = maxOf(s, start); val b = minOf(t, end)
                        if (b > a) total[p] = (total[p] ?: 0L) + (b - a) }
                    open.clear()
                }
            }
        }
        open.forEach { (p, s) -> val a = maxOf(s, start); if (end > a) total[p] = (total[p] ?: 0L) + (end - a) }
        total.remove(c.packageName)
        return total
    }

    private fun isLauncherOrSystem(p: String) =
        p.contains("launcher") || p == "com.android.systemui" || p.startsWith("com.samsung.android.app.aodservice") ||
            p == "com.android.settings" || p.contains("lockscreen")

    private fun mins(ms: Long) = (ms / 60_000L).toInt()

    private fun top(m: Map<String, Long>, only: Set<String>? = null): String {
        val shown = m.filterKeys { only == null || it in only }.filterKeys { !isLauncherOrSystem(it) }
        val named = shown.filterKeys { label(it) != null }.entries.sortedByDescending { it.value }.take(3)
            .map { "${label(it.key)} ${mins(it.value)}m" }
        val otherMs = shown.filterKeys { label(it) == null }.values.sum()
        return (named + if (mins(otherMs) > 0) listOf("other apps ${mins(otherMs)}m") else emptyList()).joinToString(", ")
    }

    /** Is the stored plan about today? (made by today's planner, or written in the last 20 h by the nightly/chat planner) */
    fun planFresh(c: Context): Boolean =
        Prefs.dayPlanned(c) == day.format(Date()) || System.currentTimeMillis() - Prefs.planSetAt(c) < 20 * 3_600_000L

    /** Today's plan blocks as (startMin, endMin, text). Works with one block per line or "a · b · c" lists,
     *  and skips parts headed by another weekday ("Sat 12: …"). */
    fun todayBlocks(c: Context): List<Triple<Int, Int, String>> {
        val re = Regex("""(\d{1,2}):(\d{2})\s*[-–]\s*(\d{1,2}):(\d{2})\s+([^·\n]+)""")
        val days = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat")
        val todayAbbr = days[Calendar.getInstance().get(Calendar.DAY_OF_WEEK) - 1]
        val writtenToday = day.format(Date(Prefs.planSetAt(c))) == day.format(Date())
        val out = mutableListOf<Triple<Int, Int, String>>()
        var active = true
        for (seg in Prefs.plan(c).split("\n", " · ", "·")) {
            val t = seg.trim().lowercase()
            val head = days.firstOrNull { t.startsWith(it) }
            when {
                head != null -> active = head == todayAbbr
                t.startsWith("tomorrow") -> active = !writtenToday
                t.startsWith("today") || t.startsWith("tonight") -> active = writtenToday
            }
            if (!active) continue
            re.findAll(seg).forEach { m ->
                val g = m.groupValues
                out.add(Triple(g[1].toInt() * 60 + g[2].toInt(), g[3].toInt() * 60 + g[4].toInt(), g[5].trim()))
            }
        }
        return out.filter { it.second > it.first }
    }

    private fun minuteOfDay(t: Long) = Calendar.getInstance().apply { timeInMillis = t }.let {
        it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }

    private fun atMinute(m: Int): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, m / 60); set(Calendar.MINUTE, m % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    fun tick(c: Context) {
        try {
            scrubNotes(c)
            Prefs.migrateV11(c)
            val why = try { check(c) } catch (e: Exception) { "error: ${e.message?.take(60)}" }
            Prefs.setWatchLog(c, hm.format(Date()) + " " + why)
        } finally { schedule(c) }
    }

    private fun check(c: Context): String {
        if (!hasAccess(c)) return "no usage access"
        val now = System.currentTimeMillis()
        if (now < Prefs.quietUntil(c)) return "quiet time"
        if (now - Prefs.lastCallEnd(c) < 20 * 60_000L) return "a call ended <20 min ago"
        if (now - Prefs.lastSurprise(c) < 40 * 60_000L) return "surprise call <40 min ago"
        val today = day.format(Date(now))
        if (Prefs.surpriseDay(c) == today && Prefs.surpriseCount(c) >= 4) return "4 surprise calls today"
        if (!Offline.online(c)) return "offline"

        // 1) Night: after lights-out, still on the phone.
        if (Prefs.nightWatchOn(c)) {
            val lo = Prefs.lightsOut(c).split(":").map { it.toIntOrNull() ?: 0 }
            val loMin = lo[0] * 60 + lo.getOrElse(1) { 0 }
            val m = minuteOfDay(now)
            val late = (m >= loMin + 20) || m < 5 * 60
            val nightKey = day.format(Date(now - 6 * 3_600_000L))
            if (late && Prefs.nightFired(c) != nightKey) {
                val u = usage(c, now - 20 * 60_000L, now).filterKeys { !isLauncherOrSystem(it) }
                val used = u.values.sum()
                if (used >= 12 * 60_000L) {
                    Prefs.setNightFired(c, nightKey)
                    fire(c, today, TAG + "it's ${hm.format(Date(now))}, past his ${Prefs.lightsOut(c)} lights-out, and he's been on the phone " +
                        "${mins(used)} of the last 20 min (${top(u)}). SURPRISE NIGHT CHECK: under a minute. Name what you saw, " +
                        "get the phone down and him in bed now, confirm tomorrow's wake time. No lecture.")
                    return "FIRED night check"
                }
            }
        }

        // 2) Work/study block: drifting on distracting apps.
        if (!Prefs.watchOn(c)) return "work-block watch off"
        if (!planFresh(c)) return "no fresh plan for today"
        Schedule.busyAt(c, now)?.let { return "in a timetable event (${it.title.take(30)})" }
        val m = minuteOfDay(now)
        val b = todayBlocks(c).firstOrNull { m >= it.first && m < it.second } ?: return "no plan block now (${todayBlocks(c).size} blocks today)"
        if (NOT_WATCHED.containsMatchIn(b.third)) return "block not watched (${b.third.take(30)})"
        if (m - b.first < 10) return "block started <10 min ago"
        val key = today + " " + b.first
        if (Prefs.blockFired(c) == key) return "already called for this block"
        val start = atMinute(b.first)
        val u = usage(c, start, now)
        val bad = u.filterKeys { it in APPS.keys }
        val badMs = bad.values.sum()
        val elapsed = now - start
        val limit = maxOf(8 * 60_000L, elapsed / 4)
        if (badMs < limit) return "ok: ${mins(badMs)} of ${mins(limit)} min allowed on distracting apps"
        Prefs.setBlockFired(c, key)
        val blockName = "%02d:%02d-%02d:%02d %s".format(b.first / 60, b.first % 60, b.second / 60, b.second % 60, b.third)
        fire(c, today, TAG + "his plan right now is \"$blockName\", but in the ${mins(elapsed)} min since it started he's spent " +
            "${mins(badMs)} min on ${top(bad)}. SURPRISE CHECK: open with what you saw (short, a little sarcastic), ask what he's " +
            "actually doing, get him back on the block NOW and get the exact time he'll finish it. Under 2 minutes, then end.")
        return "FIRED study check"
    }

    private fun fire(c: Context, today: String, reason: String) {
        if (Prefs.surpriseDay(c) != today) Prefs.setSurpriseCount(c, today, 0)
        Prefs.setSurpriseCount(c, today, Prefs.surpriseCount(c) + 1)
        Prefs.setLastSurprise(c)
        Prefs.addNote(c, SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()) + ": Surprise call — " +
            reason.removePrefix(TAG).substringBefore(" SURPRISE").take(160))
        Prefs.setCurrentReason(c, reason)
        RingActivity.showIncoming(c, Scheduler.MODE_PLANNED, false)
    }

    /** One-paragraph phone summary for the report and the manager. */
    fun todayText(c: Context): String {
        if (!hasAccess(c)) return "(usage access not given — watchdog off)"
        val now = System.currentTimeMillis()
        val start = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }.timeInMillis
        val u = usage(c, start, now).filterKeys { !isLauncherOrSystem(it) }
        val bad = u.filterKeys { it in APPS.keys }
        val sb = StringBuilder()
        sb.append("Screen today: ${mins(u.values.sum())} min · distracting apps: ${mins(bad.values.sum())} min")
        if (bad.isNotEmpty()) sb.append(" (${top(bad)})")
        val blocks = if (planFresh(c)) todayBlocks(c) else emptyList()
        val nowMin = minuteOfDay(now)
        val watched = blocks.filter { !NOT_WATCHED.containsMatchIn(it.third) && it.first < nowMin }
        if (watched.isNotEmpty()) {
            sb.append("\nDuring today's work blocks:")
            watched.forEach { b ->
                val s = atMinute(b.first); val e = minOf(atMinute(b.second), now)
                val bm = usage(c, s, e).filterKeys { it in APPS.keys }
                sb.append("\n- %02d:%02d %s: ".format(b.first / 60, b.first % 60, b.third.take(40)) +
                    if (bm.isEmpty()) "clean" else "${mins(bm.values.sum())} min on ${top(bm)}")
            }
        }
        sb.append("\nWatchdog last check: ${Prefs.watchLog(c).ifBlank { "never ran" }}")
        sb.append("\nSurprise calls today: ${if (Prefs.surpriseDay(c) == day.format(Date(now))) Prefs.surpriseCount(c) else 0}")
        return sb.toString()
    }
}
