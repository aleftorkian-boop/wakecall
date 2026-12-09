package com.alef.wakecall

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max

/** Streams Gemini's 24 kHz PCM reply as call audio. */
class LivePlayer(private val rate: Int = 24000) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = true
    @Volatile private var playingUntil = 0L
    @Volatile private var gen = 0
    private var lastEnd = 0L
    private val bytesPerMs = rate * 2 / 1000.0
    private val track: AudioTrack

    init {
        val minB = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(max(minB, rate)) // ~0.5 s
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        Thread {
            try {
                while (running) {
                    var b = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    if (System.currentTimeMillis() > lastEnd + 150) {           // starting after silence → prebuffer
                        val out = java.io.ByteArrayOutputStream(); out.write(b)
                        val t0 = System.currentTimeMillis()
                        while (out.size() < (bytesPerMs * 250).toInt() && System.currentTimeMillis() - t0 < 350) {
                            val more = queue.poll(30, TimeUnit.MILLISECONDS) ?: continue
                            out.write(more)
                        }
                        b = out.toByteArray()
                        lastEnd = System.currentTimeMillis()
                    }
                    lastEnd = max(lastEnd, System.currentTimeMillis()) + (b.size / bytesPerMs).toLong()
                    val g = gen
                    var off = 0
                    while (off < b.size && running && g == gen) {
                        val n = track.write(b, off, b.size - off)
                        if (n <= 0) break
                        off += n
                    }
                }
            } catch (_: Exception) { }
        }.start()
    }

    fun write(b: ByteArray) {
        if (!running) return
        queue.offer(b)
        val now = System.currentTimeMillis()
        playingUntil = max(playingUntil, now) + (b.size / bytesPerMs).toLong()
    }

    /** Drop everything not yet played (he interrupted). */
    fun flush() {
        gen++
        queue.clear()
        playingUntil = 0
        try { track.pause(); track.flush(); track.play() } catch (_: Exception) { }
    }

    fun isPlaying() = queue.isNotEmpty() || System.currentTimeMillis() < playingUntil + 200

    fun release() {
        running = false
        queue.clear()
        try { track.pause(); track.flush(); track.stop() } catch (_: Exception) { }
        try { track.release() } catch (_: Exception) { }
    }
}

/** Continuous 16 kHz mic stream with echo cancelling; hands 40 ms chunks to onChunk. */
class LiveMic(private val onChunk: (ByteArray) -> Unit, private val onLevel: (Int) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val rate = 16000
        val minB = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        fun open(src: Int): AudioRecord? = try {
            val r = AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minB, 6400))
            if (r.state == AudioRecord.STATE_INITIALIZED) r else { r.release(); null }
        } catch (_: Exception) { null }
        val rec = open(MediaRecorder.AudioSource.VOICE_COMMUNICATION) ?: open(MediaRecorder.AudioSource.MIC) ?: return false
        running = true
        thread = Thread {
            val aec = try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null } catch (_: Exception) { null }
            val ns = try { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null } catch (_: Exception) { null }
            val buf = ShortArray(640) // 40 ms
            var tick = 0
            try {
                rec.startRecording()
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val out = ByteArray(n * 2)
                    var sum = 0.0
                    for (i in 0 until n) {
                        val v = buf[i].toInt()
                        out[i * 2] = (v and 0xff).toByte()
                        out[i * 2 + 1] = (v shr 8 and 0xff).toByte()
                        sum += v.toDouble() * v
                    }
                    if (++tick % 3 == 0) onLevel(kotlin.math.sqrt(sum / n).toInt())
                    onChunk(out)
                }
            } catch (_: Exception) {
            } finally {
                try { rec.stop() } catch (_: Exception) { }
                rec.release()
                try { aec?.release() } catch (_: Exception) { }
                try { ns?.release() } catch (_: Exception) { }
            }
        }.also { it.start() }
        return true
    }

    fun stop() {
        running = false
        val t = thread; thread = null
        if (t != null && t != Thread.currentThread()) try { t.join(800) } catch (_: InterruptedException) { }
    }
}
