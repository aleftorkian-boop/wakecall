package com.alef.wakecall

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * One mic stream for the whole call. Keeps ~0.6 s of audio from before speech is detected,
 * so interrupting Claude doesn't lose your first words.
 *  - SPEAKING: Claude is talking; detects you cutting in (barge-in) and starts recording.
 *  - LISTENING: waits for you to speak, records until ~1 s of silence.
 */
class VoiceInput(private val cb: Callback) {

    interface Callback {
        fun onLevel(level: Int)
        fun onBargeIn()
        fun onSpeechStart()
        /** Recorded utterance (16 kHz mono PCM), or null if you stayed silent. */
        fun onUtterance(pcm: ShortArray?)
    }

    enum class Mode { OFF, SPEAKING, SPEAKING_NO_BARGE, LISTENING }

    companion object {
        const val RATE = 16000
        private const val FRAME = 320 // 20 ms
    }

    @Volatile private var requested = Mode.OFF
    @Volatile private var gen = 0
    @Volatile private var running = false
    private var thread: Thread? = null

    fun setMode(m: Mode) { requested = m; gen++ }

    fun start() {
        if (running) return
        running = true
        thread = Thread { loop() }.also { it.start() }
    }

    fun stop() {
        running = false
        val t = thread; thread = null
        if (t != null && t != Thread.currentThread()) try { t.join(800) } catch (_: InterruptedException) { }
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        fun open(src: Int): AudioRecord? = try {
            val r = AudioRecord(src, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, 8 * FRAME * 2))
            if (r.state == AudioRecord.STATE_INITIALIZED) r else { r.release(); null }
        } catch (_: Exception) { null }
        val rec = open(MediaRecorder.AudioSource.VOICE_COMMUNICATION) ?: open(MediaRecorder.AudioSource.MIC)
            ?: run { running = false; return }
        val aec = try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null } catch (_: Exception) { null }
        val ns = try { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null } catch (_: Exception) { null }

        val preroll = ArrayDeque<ShortArray>()
        var capture: ArrayList<ShortArray>? = null
        var mode = Mode.OFF
        var seenGen = -1
        var frames = 0
        var floor = 0.0
        var loud = 0
        var quiet = 0
        var levelTick = 0

        try {
            rec.startRecording()
            while (running) {
                val buf = ShortArray(FRAME)
                val n = rec.read(buf, 0, FRAME)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) { val v = buf[i].toDouble(); sum += v * v }
                val rms = sqrt(sum / n)
                if (++levelTick % 5 == 0) cb.onLevel(rms.toInt())

                if (gen != seenGen) { // main thread changed the mode
                    seenGen = gen
                    mode = requested
                    frames = 0; floor = 0.0; loud = 0; quiet = 0
                    capture = null
                }
                frames++

                when (mode) {
                    Mode.OFF, Mode.SPEAKING_NO_BARGE -> { }
                    Mode.SPEAKING -> {
                        // Let the echo canceller settle, then learn how loud Claude's echo is.
                        if (frames <= 30) {
                            if (frames > 15) floor = max(floor, rms)
                        } else {
                            val thr = max(floor * 3.0, 500.0)
                            if (rms > thr) loud++ else { loud = max(0, loud - 1); floor = floor * 0.97 + rms * 0.03 }
                            if (loud >= 12) {
                                capture = ArrayList(preroll); capture!!.add(buf)
                                mode = Mode.LISTENING
                                floor = 150.0; quiet = 0; loud = 99
                                cb.onBargeIn()
                                preroll.addLast(buf); trim(preroll)
                                continue
                            }
                        }
                    }
                    Mode.LISTENING -> {
                        val cap = capture
                        if (cap == null) {
                            if (frames <= 10) { floor = if (frames == 1) rms else min(floor, rms) }
                            else {
                                val startThr = max(floor * 3.0, 400.0)
                                loud = if (rms > startThr) loud + 1 else 0
                                if (loud >= 5) {
                                    capture = ArrayList(preroll).also { it.add(buf) }
                                    quiet = 0
                                    cb.onSpeechStart()
                                } else if (frames > 400) { // ~8 s of nothing
                                    mode = Mode.OFF
                                    cb.onUtterance(null)
                                }
                            }
                        } else {
                            cap.add(buf)
                            val endThr = max(floor * 2.0, 350.0)
                            quiet = if (rms < endThr) quiet + 1 else 0
                            if (quiet >= 50 || cap.size >= 1500) { // 1 s silence or 30 s max
                                mode = Mode.OFF
                                capture = null
                                cb.onUtterance(flatten(cap))
                            }
                        }
                    }
                }
                preroll.addLast(buf); trim(preroll)
            }
        } catch (_: Exception) {
        } finally {
            try { rec.stop() } catch (_: Exception) { }
            rec.release()
            try { aec?.release() } catch (_: Exception) { }
            try { ns?.release() } catch (_: Exception) { }
        }
    }

    private fun trim(q: ArrayDeque<ShortArray>) { while (q.size > 30) q.removeFirst() } // 0.6 s

    private fun flatten(frames: List<ShortArray>): ShortArray {
        val out = ShortArray(frames.sumOf { it.size })
        var i = 0
        for (f in frames) { f.copyInto(out, i); i += f.size }
        return out
    }
}

object Wav {
    fun encode(pcm: ShortArray, rate: Int = VoiceInput.RATE): ByteArray {
        val data = pcm.size * 2
        val out = ByteArrayOutputStream(44 + data)
        fun i32(v: Int) { out.write(v and 0xff); out.write(v shr 8 and 0xff); out.write(v shr 16 and 0xff); out.write(v shr 24 and 0xff) }
        fun i16(v: Int) { out.write(v and 0xff); out.write(v shr 8 and 0xff) }
        out.write("RIFF".toByteArray()); i32(36 + data); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); i32(16); i16(1); i16(1); i32(rate); i32(rate * 2); i16(2); i16(16)
        out.write("data".toByteArray()); i32(data)
        for (s in pcm) i16(s.toInt())
        return out.toByteArray()
    }
}
