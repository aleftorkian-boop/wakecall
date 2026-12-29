package com.alef.wakecall

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Athena's own voice for mornings without internet: short lines recorded while there is internet and kept on the phone.
 * General lines are reused; one line about the next morning is made each evening.
 */
object WakeLines {
    private const val PER_DAY = 5
    @Volatile private var busy = false

    class Line(val text: String, val file: File?)

    private fun dir(c: Context) = File(c.filesDir, "wake").apply { mkdirs() }
    private fun day(offset: Int): Calendar = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, offset) }
    private fun key(cal: Calendar) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)

    private fun general(c: Context, i: Int) = File(dir(c), "g_${Prefs.geminiVoice(c)}_$i.wav")
    private fun dayFile(c: Context, k: String) = File(dir(c), "d_$k.wav")

    fun recorded(c: Context) = Logic.WAKE_LINES.indices.count { general(c, it).exists() }

    /** The line for that morning from today's data; "" when nothing is fixed before noon. */
    private fun textFor(c: Context, offset: Int): String {
        val first = Schedule.blocks(c, offset).firstOrNull { it.end > it.start } ?: return ""
        val cal = Calendar.getInstance().apply { timeInMillis = first.start }
        val min = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        if (min >= 12 * 60) return ""
        return Logic.wakeLineFor(SimpleDateFormat("EEEE", Locale.US).format(cal.time), first.title, min)
    }

    /** What to play this morning, best first. A day line is used only if it still matches the schedule. */
    fun forNow(c: Context): List<Line> {
        val k = key(day(0))
        val text = textFor(c, 0)
        val out = mutableListOf<Line>()
        if (text.isNotBlank()) out.add(Line(text, dayFile(c, k).takeIf { it.exists() && Prefs.wakeDayLine(c) == "$k|$text" }))
        val all = Logic.WAKE_LINES.indices.map { Line(Logic.WAKE_LINES[it], general(c, it).takeIf { f -> f.exists() }) }
        // Her recorded voice first, a different start each day.
        val shift = day(0).get(Calendar.DAY_OF_YEAR)
        fun rotate(l: List<Line>) = if (l.isEmpty()) l else l.indices.map { l[(it + shift) % l.size] }
        out += rotate(all.filter { it.file != null }) + rotate(all.filter { it.file == null })
        return out
    }

    /** Cheap check: is there anything to record now? */
    fun due(c: Context): Boolean {
        if (Prefs.geminiKey(c).isBlank()) return false
        val today = key(day(0)); val used = Prefs.wakeRec(c).let { if (it.startsWith(today)) it.substringAfter("|").toIntOrNull() ?: 0 else 0 }
        if (recorded(c) < Logic.WAKE_LINES.size && used < PER_DAY) return true
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (h in 6..18 || used >= PER_DAY + 3) return false
        val off = if (h < 6) 0 else 1
        val text = textFor(c, off)
        return text.isNotBlank() && Prefs.wakeDayLine(c) != "${key(day(off))}|$text"
    }

    /** Blocking. Called every ~15 min: tomorrow's line in the evening, then a few general ones until the set is full. */
    fun refresh(c: Context, all: Boolean = false): Int {
        if (busy || Prefs.geminiKey(c).isBlank() || !Offline.online(c)) return 0
        busy = true
        var made = 0
        try {
            val today = key(day(0))
            var used = Prefs.wakeRec(c).let { if (it.startsWith(today)) it.substringAfter("|").toIntOrNull() ?: 0 else 0 }
            fun count() { used++; made++; Prefs.setWakeRec(c, "$today|$used") }
            val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            // After midnight "tomorrow morning" is today.
            val off = if (h < 6) 0 else 1
            if (h >= 19 || h < 6) {
                val k = key(day(off)); val text = textFor(c, off)
                if (text.isNotBlank() && Prefs.wakeDayLine(c) != "$k|$text" && (used < PER_DAY + 3))
                    if (record(c, text, dayFile(c, k))) { Prefs.setWakeDayLine(c, "$k|$text"); count() }
            }
            for (i in Logic.WAKE_LINES.indices) {
                if (!all && (made >= 2 || used >= PER_DAY)) break
                val f = general(c, i)
                if (f.exists()) continue
                if (!record(c, Logic.WAKE_LINES[i], f)) break // quota used up or no connection: go on tomorrow
                count()
            }
            // Old day lines are useless; another voice's set goes once this one is complete.
            dir(c).listFiles()?.forEach { f ->
                if (f.name.startsWith("d_") && f.name.substring(2, 12) < today) f.delete()
                if (f.name.startsWith("g_") && !f.name.startsWith("g_${Prefs.geminiVoice(c)}_") && recorded(c) == Logic.WAKE_LINES.size) f.delete()
                if (f.name.endsWith(".tmp")) f.delete()
            }
        } catch (_: Exception) {
        } finally { busy = false }
        return made
    }

    private fun record(c: Context, text: String, to: File): Boolean {
        val a = GeminiTts.synthesize(c, text, GeminiTts.style(Scheduler.MODE_WAKE)) ?: return false
        val tmp = File(to.path + ".tmp")
        writeWav(tmp, a.pcm, a.rate)
        return tmp.renameTo(to)
    }

    /** 16-bit mono WAV, so the normal media player can play it on the alarm channel. */
    fun writeWav(f: File, pcm: ByteArray, rate: Int) {
        RandomAccessFile(f, "rw").use { o ->
            o.setLength(0)
            fun i32(v: Int) = o.write(byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte()))
            fun i16(v: Int) = o.write(byteArrayOf(v.toByte(), (v shr 8).toByte()))
            o.writeBytes("RIFF"); i32(36 + pcm.size); o.writeBytes("WAVEfmt "); i32(16); i16(1); i16(1)
            i32(rate); i32(rate * 2); i16(2); i16(16); o.writeBytes("data"); i32(pcm.size); o.write(pcm)
        }
    }
}
