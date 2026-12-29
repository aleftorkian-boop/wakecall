package com.alef.wakecall

import android.app.DownloadManager
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Gemma on the phone, only for when Claude can't be reached. It never answers him and never does time maths:
 * it turns his words into one small command, and the app looks up the answer (see Talk.run).
 */
object LocalBrain {
    private const val NAME = "gemma-4-E2B-it.litertlm"
    private const val URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/$NAME?download=true"
    private const val MIN_BYTES = 2_000_000_000L

    private fun dir(c: Context) = File(c.getExternalFilesDir(null), "models")
    fun file(c: Context) = File(dir(c), NAME)
    private fun part(c: Context) = File(dir(c), "$NAME.part")
    private fun there(c: Context) = file(c).length() > MIN_BYTES
    /** Also finishes a download that completed while nobody was looking. */
    fun installed(c: Context) = there(c) || (Prefs.gemmaDownload(c) != 0L && state(c) == "Ready")

    // ---------- download ----------

    fun download(c: Context): String {
        if (installed(c)) return "Already installed."
        val free = c.getExternalFilesDir(null)?.usableSpace ?: 0L
        if (free < 4_000_000_000L) return "Needs about 4 GB of free space."
        delete(c)
        return try {
            val r = DownloadManager.Request(Uri.parse(URL)).setTitle("Athena's offline brain (Gemma)")
                .setDescription("2.6 GB, Wi-Fi only").setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(c, "models", part(c).name)
            Prefs.setGemmaDownload(c, c.getSystemService(DownloadManager::class.java).enqueue(r))
            "Downloading on Wi-Fi. You can close the app."
        } catch (e: Exception) { "Couldn't start: ${e.message?.take(80)}" }
    }

    fun delete(c: Context) {
        Prefs.gemmaDownload(c).takeIf { it != 0L }?.let { try { c.getSystemService(DownloadManager::class.java).remove(it) } catch (_: Exception) { } }
        Prefs.setGemmaDownload(c, 0L)
        part(c).delete(); file(c).delete()
    }

    /** One line for settings; also finishes a completed download. */
    fun state(c: Context): String {
        if (there(c)) return "Ready"
        val id = Prefs.gemmaDownload(c)
        if (id == 0L) return "Not installed (2.6 GB)"
        return try {
            c.getSystemService(DownloadManager::class.java).query(DownloadManager.Query().setFilterById(id)).use { q ->
                if (q == null || !q.moveToFirst()) { Prefs.setGemmaDownload(c, 0L); return "Not installed (2.6 GB)" }
                fun l(k: String) = q.getLong(q.getColumnIndexOrThrow(k))
                when (l(DownloadManager.COLUMN_STATUS).toInt()) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        val ok = part(c).length() > MIN_BYTES && part(c).renameTo(file(c))
                        Prefs.setGemmaDownload(c, 0L)
                        if (ok) "Ready" else { part(c).delete(); "Download was incomplete. Tap to retry" }
                    }
                    DownloadManager.STATUS_FAILED -> { val why = l(DownloadManager.COLUMN_REASON); delete(c); "Failed ($why). Tap to retry" }
                    DownloadManager.STATUS_PAUSED -> "Waiting for Wi-Fi"
                    else -> { val all = l(DownloadManager.COLUMN_TOTAL_SIZE_BYTES); val got = l(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                        if (all > 0) "Downloading ${got * 100 / all}%" else "Starting…" }
                }
            }
        } catch (_: Exception) { "Unknown" }
    }

    // ---------- one command ----------

    fun prompt(c: Context) = """
You turn Alef's message into exactly ONE JSON object. Never answer him, never explain. Output only the JSON.
Pick "do":
now = he asks what to do now or next
day = he asks what is on a day
free = he asks if he is free or busy, or when
done = he finished a task
move = he wants a task at another day or time
add = he wants a new task or reminder
stop_calls = he wants no more calls
unknown = anything else
Copy "task" from TASKS when he means one of them. "day" is today, tomorrow, or Mon Tue Wed Thu Fri Sat Sun. "time" is 24-hour HH:mm. Leave out what he didn't say.
Examples:
"what now" -> {"do":"now"}
"am I free thursday at 7 30 pm" -> {"do":"free","day":"Thu","time":"19:30"}
"what's on tomorrow" -> {"do":"day","day":"tomorrow"}
"finished the cover draft" -> {"do":"done","task":"cover draft"}
"push the cover to 2pm" -> {"do":"move","task":"cover","time":"14:00"}
"remind me to call mom on friday" -> {"do":"add","task":"Call mom","day":"Fri"}
"how was your day" -> {"do":"unknown"}
Now: ${SimpleDateFormat("EEE d MMM, HH:mm", Locale.US).format(Date())}
TASKS:
${Tasks.open(c).take(12).joinToString("\n") { "- ${it.text.take(70)}" }.ifBlank { "(none)" }}
""".trim()

    /** Why the last try failed, in the library's own words. "" = it worked. */
    @Volatile var lastError = ""; private set

    /** Blocking, up to 90 s the first time (the model has to load). null = no usable command, see [lastError]. */
    fun command(c: Context, text: String): JSONObject? {
        lastError = ""
        val raw = run(c, prompt(c), text.take(400)) ?: run { if (lastError.isBlank()) lastError = "Gemma stopped or took too long"; return null }
        val i = raw.indexOf('{'); val j = raw.indexOf('}', maxOf(i, 0))
        if (i < 0 || j <= i) { lastError = "no command in: ${raw.take(80)}"; return null }
        return try { JSONObject(raw.substring(i, j + 1)) } catch (_: Exception) { lastError = "unreadable: ${raw.take(80)}"; null }
    }

    private var conn: ServiceConnection? = null
    @Volatile private var remote: Messenger? = null
    private val main = Handler(Looper.getMainLooper())

    @Synchronized private fun run(c: Context, system: String, text: String): String? {
        val app = c.applicationContext
        main.removeCallbacksAndMessages(null)
        if (remote == null) {
            val up = CountDownLatch(1)
            val s = object : ServiceConnection {
                override fun onServiceConnected(n: ComponentName?, b: IBinder?) { remote = Messenger(b); up.countDown() }
                override fun onServiceDisconnected(n: ComponentName?) { remote = null }
            }
            conn = s
            if (!app.bindService(Intent(app, BrainService::class.java), s, Context.BIND_AUTO_CREATE)) return null
            if (!up.await(5, TimeUnit.SECONDS)) { release(app); return null }
        }
        val done = CountDownLatch(1); var out: String? = null
        val back = Messenger(Handler(Looper.getMainLooper()) { m -> out = m.data.getString("text"); m.data.getString("error")?.let { lastError = it }; done.countDown(); true })
        val r = remote
        try {
            // If Gemma crashes, only its own process dies; stop waiting then.
            r?.binder?.linkToDeath({ done.countDown() }, 0)
            r?.send(Message.obtain(null, 1).apply { data = Bundle().apply { putString("system", system); putString("text", text); putString("path", file(app).path) }; replyTo = back }) ?: return null
        } catch (_: Exception) { release(app); return null }
        done.await(90, TimeUnit.SECONDS) // the very first load prepares files and can be slow
        if (out == null) release(app) else main.postDelayed({ release(app) }, 3 * 60_000L) // give the memory back after 3 quiet minutes
        return out?.takeIf { it.isNotBlank() }
    }

    private fun release(app: Context) { conn?.let { try { app.unbindService(it) } catch (_: Exception) { } }; conn = null; remote = null }
}

/** Runs in its own process: Gemma needs a lot of memory, and a crash there must never take the alarm with it. */
class BrainService : Service() {
    private val thread = HandlerThread("gemma").apply { start() }
    private var engine: Engine? = null
    private val box by lazy { Messenger(Handler(thread.looper) { m -> work(m); true }) }

    override fun onBind(i: Intent?): IBinder = box.binder

    private fun work(m: Message) {
        val d = m.data; val back = m.replyTo
        val path = d.getString("path") ?: ""; val system = d.getString("system") ?: ""; val said = d.getString("text") ?: ""
        var error = ""
        val text = try { answer(path, system, said) } catch (t: Throwable) {
            error = (gpuError + "\n" + (t.message ?: t.javaClass.simpleName)).trim().take(600)
            drop(); ""
        }
        if (error.isNotBlank()) android.util.Log.w("AthenaGemma", error)
        try { back?.send(Message.obtain(null, 2).apply { data = Bundle().apply { putString("text", text); if (error.isNotBlank()) putString("error", error) } }) } catch (_: Exception) { }
    }

    private var gpuError = ""
    private var onGpu = false

    /**
     * GPU first. The library may accept the GPU while loading and fail only on the first message, so a failure there
     * also moves to the CPU and asks again. If the GPU kills the whole process, the marker is still there and the CPU is used from then on.
     */
    private fun answer(path: String, system: String, said: String): String {
        val bad = File(filesDir, "gemma_gpu_failed_19")
        if (engine == null && !bad.exists()) {
            bad.createNewFile()
            try { engine = load(path, Backend.GPU()); onGpu = true } catch (t: Throwable) { gpuError = "GPU: " + why(t) }
        }
        if (engine != null && onGpu) {
            try { val r = say(system, said); bad.delete(); return r } catch (t: Throwable) { gpuError = "GPU: " + why(t); drop() }
        }
        if (engine == null) { engine = load(path, Backend.CPU()); onGpu = false }
        return say(system, said)
    }

    private fun why(t: Throwable) = (t.message ?: t.javaClass.simpleName).take(250)

    private fun load(path: String, on: Backend) =
        Engine(EngineConfig(modelPath = path, backend = on, maxNumTokens = 1536, cacheDir = cacheDir.path)).also { it.initialize() }

    private fun say(system: String, said: String) = engine!!.createConversation(ConversationConfig(systemInstruction = Contents.of(system),
        samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0), maxOutputToken = 80)).use { it.sendMessage(said).toString() }

    private fun drop() { try { engine?.close() } catch (_: Throwable) { }; engine = null; onGpu = false }

    override fun onDestroy() {
        super.onDestroy()
        android.os.Process.killProcess(android.os.Process.myPid()) // the quickest way to give 2 GB back
    }
}

/** Runs when there is internet: sorts what he wrote offline and records wake-up lines. */
class CatchUpJob : JobService() {
    companion object {
        private const val ID = 78
        fun schedule(c: Context) {
            try {
                val js = c.getSystemService(JobScheduler::class.java)
                if (js.getPendingJob(ID) != null) return
                js.schedule(JobInfo.Builder(ID, ComponentName(c, CatchUpJob::class.java)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build())
            } catch (_: Exception) { }
        }
    }
    override fun onStartJob(p: JobParameters): Boolean {
        val app = applicationContext
        Thread { try { Thread.sleep(2000); Talk.flush(app); WakeLines.refresh(app) } catch (_: Exception) { } finally { jobFinished(p, false) } }.start()
        return true
    }
    override fun onStopJob(p: JobParameters) = false
}
