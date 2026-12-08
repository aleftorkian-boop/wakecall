package com.alef.wakecall

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Listens to the mic while Claude is talking and fires onVoice() when Alef starts speaking.
 * Uses the phone's echo canceller plus a threshold calibrated on the first ~0.4 s,
 * so Claude's own voice from the speaker shouldn't trigger it (phone-dependent).
 */
class BargeIn(private val onLevel: (Int) -> Unit, private val onVoice: () -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread { loop() }.also { it.start() }
    }

    fun stop() {
        running = false
        val t = thread
        thread = null
        if (t != null && t != Thread.currentThread()) {
            try { t.join(600) } catch (_: InterruptedException) { }
        }
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val rate = 16000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        fun open(src: Int): AudioRecord? = try {
            val r = AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, 6400))
            if (r.state == AudioRecord.STATE_INITIALIZED) r else { r.release(); null }
        } catch (_: Exception) { null }
        val rec = open(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            ?: open(MediaRecorder.AudioSource.MIC)
            ?: run { running = false; return }
        val aec = try {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
        } catch (_: Exception) { null }
        val ns = try {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
        } catch (_: Exception) { null }

        val buf = ShortArray(320) // 20 ms frames
        var frames = 0
        var floor = 0.0   // running estimate of echo + room noise
        var loud = 0
        try {
            rec.startRecording()
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) { val v = buf[i].toDouble(); sum += v * v }
                val rms = sqrt(sum / n)
                frames++
                if (frames % 5 == 0) onLevel(rms.toInt())
                if (frames <= 10) { floor = max(floor, rms); continue } // ~0.2 s calibration
                val threshold = max(floor * 3.0, 500.0)
                if (rms > threshold) {
                    loud++
                } else {
                    loud = max(0, loud - 1)
                    floor = floor * 0.97 + rms * 0.03 // adapt slowly to the echo level
                }
                if (loud >= 12) { // ~0.25 s of voice clearly above the echo
                    running = false
                    onVoice()
                }
            }
        } catch (_: Exception) {
        } finally {
            try { rec.stop() } catch (_: Exception) { }
            rec.release()
            try { aec?.release() } catch (_: Exception) { }
            try { ns?.release() } catch (_: Exception) { }
        }
    }
}
