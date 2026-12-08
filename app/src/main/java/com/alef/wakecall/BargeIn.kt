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
class BargeIn(private val onVoice: () -> Unit) {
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
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, 6400)
            )
        } catch (_: Exception) { running = false; return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); running = false; return }
        val aec = try {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
        } catch (_: Exception) { null }
        val ns = try {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
        } catch (_: Exception) { null }

        val buf = ShortArray(320) // 20 ms frames
        var frames = 0
        var baseline = 0.0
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
                if (frames <= 20) { baseline = max(baseline, rms); continue } // calibrate on echo
                val threshold = max(baseline * 2.5, 900.0)
                loud = if (rms > threshold) loud + 1 else max(0, loud - 1)
                if (loud >= 12) { // ~0.25 s of clear voice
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
