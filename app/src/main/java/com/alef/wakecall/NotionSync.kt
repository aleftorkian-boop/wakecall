package com.alef.wakecall

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Two-way bridge to Claude in the chat app, through one Notion page:
 *  - INBOX code block: Claude writes a WAKECALL-UPDATE there; the app applies it and writes back "✓ applied".
 *  - LIVE STATE code block: the app writes its full current state there for Claude to read.
 */
object NotionSync {
    private const val API = "https://api.notion.com/v1"
    private val JSON = "application/json".toMediaType()
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    @Volatile private var running = false

    fun configured(c: Context) = Prefs.notionKey(c).isNotBlank() && pageId(Prefs.notionPage(c)) != null

    /** Accepts a Notion link or raw id. */
    fun pageId(link: String): String? {
        val hex = Regex("[0-9a-fA-F]{32}").findAll(link.replace("-", "")).lastOrNull()?.value ?: return null
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
    }

    private fun req(c: Context, url: String) = Request.Builder().url(url)
        .header("Authorization", "Bearer ${Prefs.notionKey(c)}")
        .header("Notion-Version", "2022-06-28")

    private fun call(c: Context, method: String, url: String, body: JSONObject? = null): JSONObject {
        val b = req(c, url)
        val rb = body?.toString()?.toRequestBody(JSON)
        when (method) {
            "GET" -> b.get()
            "PATCH" -> b.patch(rb ?: "{}".toRequestBody(JSON))
            else -> b.post(rb ?: "{}".toRequestBody(JSON))
        }
        http.newCall(b.build()).execute().use { r ->
            val txt = r.body?.string() ?: ""
            if (!r.isSuccessful) throw RuntimeException(when (r.code) {
                401 -> "key rejected — copy the API token again (starts with ntn_) and paste it in Integration key"
                404 -> "page not shared — on the WakeCall page in Notion: ••• → Connections → add WakeCall"
                400 -> "bad page link — paste the link of the WakeCall page (Share → Copy link)"
                else -> "Notion ${r.code}: ${txt.take(140)}"
            })
            return JSONObject(txt)
        }
    }

    private fun richText(text: String): JSONArray {
        val a = JSONArray()
        var i = 0
        val t = text.ifEmpty { " " }
        while (i < t.length && a.length() < 95) {
            val end = minOf(t.length, i + 1900)
            a.put(JSONObject().put("type", "text").put("text", JSONObject().put("content", t.substring(i, end))))
            i = end
        }
        return a
    }

    private fun codeBlock(text: String) = JSONObject().put("object", "block").put("type", "code")
        .put("code", JSONObject().put("language", "plain text").put("rich_text", richText(text)))

    private fun heading(text: String) = JSONObject().put("object", "block").put("type", "heading_2")
        .put("heading_2", JSONObject().put("rich_text", richText(text)))

    private fun para(text: String) = JSONObject().put("object", "block").put("type", "paragraph")
        .put("paragraph", JSONObject().put("rich_text", richText(text)))

    /** Find or create the inbox + state code blocks on the page. */
    private fun ensureBlocks(c: Context, page: String) {
        if (Prefs.notionInbox(c).isNotBlank() && Prefs.notionState(c).isNotBlank()) return
        fun codeIds(): List<String> {
            val res = call(c, "GET", "$API/blocks/$page/children?page_size=100").optJSONArray("results") ?: JSONArray()
            return (0 until res.length()).map { res.getJSONObject(it) }.filter { it.optString("type") == "code" }.map { it.getString("id") }
        }
        var ids = codeIds()
        if (ids.size < 2) {
            val children = JSONArray()
                .put(heading("Inbox — Claude → app"))
                .put(para("Claude writes a WAKECALL-UPDATE block in the code box below. The app applies it within ~15 minutes (or when opened) and replaces it with a ✓ line."))
                .put(codeBlock("(empty)"))
                .put(heading("Live state — app → Claude"))
                .put(para("Written by the app. Don't edit."))
                .put(codeBlock("(not synced yet)"))
            call(c, "PATCH", "$API/blocks/$page/children", JSONObject().put("children", children))
            ids = codeIds()
        }
        if (ids.size >= 2) { Prefs.setNotionInbox(c, ids[0]); Prefs.setNotionState(c, ids[1]) }
    }

    private fun blockText(c: Context, id: String): String {
        val b = call(c, "GET", "$API/blocks/$id")
        val rt = b.optJSONObject("code")?.optJSONArray("rich_text") ?: return ""
        return (0 until rt.length()).joinToString("") { rt.getJSONObject(it).optString("plain_text") }
    }

    private fun setBlock(c: Context, id: String, text: String) {
        call(c, "PATCH", "$API/blocks/$id", JSONObject().put("code",
            JSONObject().put("language", "plain text").put("rich_text", richText(text))))
    }

    /** Blocking. Pull Claude's inbox, then push the live state. Returns a status line. */
    fun sync(c: Context): String {
        if (!configured(c)) return "not set up"
        if (running) return "already syncing"
        running = true
        val stamp = SimpleDateFormat("EEE HH:mm", Locale.US).format(Date())
        try {
            val page = pageId(Prefs.notionPage(c))!!
            ensureBlocks(c, page)
            val inbox = Prefs.notionInbox(c); val state = Prefs.notionState(c)

            // 1) pull
            val text = blockText(c, inbox)
            if (text.contains(Report.MARK)) {
                val parsed = Report.parse(text)
                if (parsed == null) {
                    setBlock(c, inbox, "✗ $stamp: couldn't read that update (invalid JSON). Nothing applied.")
                } else {
                    for (k in listOf("add_calls", "calls")) parsed.json.optJSONArray(k)?.let { a ->
                        for (i in 0 until a.length()) a.optJSONObject(i)?.put("chat", true)
                    }
                    // If Claude wrote something newer meanwhile, leave it for the next sync instead of wiping it.
                    fun answer(t: String) { if (blockText(c, inbox) == text) setBlock(c, inbox, t) }
                    val summary = parsed.summary.replace("\n", "; ")
                    if (Report.needsPermission(parsed)) {
                        val only = JSONObject()
                        parsed.json.optJSONObject("settings")?.let { only.put("settings", it) }
                        parsed.json.optJSONObject("wake_daily")?.let { only.put("wake_daily", it) }
                        Prefs.setPendingUpdate(c, only.toString())   // he approves settings in the app
                        Report.withoutSettings(parsed)?.let { Report.apply(c, it) }
                        answer("✓ $stamp applied: $summary (settings waiting for his Allow in the app)")
                    } else {
                        Report.apply(c, parsed)
                        answer("✓ $stamp applied: $summary")
                    }
                }
            }

            // 2) push
            Mind.check(c)
            setBlock(c, state, Report.build(c, sinceLast = false, maxCalls = 5))
            Prefs.setNotionStatus(c, "OK $stamp")
            return "OK $stamp"
        } catch (e: Exception) {
            val msg = "failed $stamp: ${e.message?.take(140)}"
            Prefs.setNotionStatus(c, msg)
            return msg
        } finally {
            running = false
        }
    }

    fun syncAsync(c: Context) {
        val app = c.applicationContext
        if (!configured(app)) return
        Thread { sync(app) }.start()
    }

    /** Every ~15 min while the phone is awake. */
    fun schedulePeriodic(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(c, 77, Intent(c, SyncReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        am.cancel(pi)
        if (configured(c)) am.setInexactRepeating(AlarmManager.RTC, System.currentTimeMillis() + 60_000L,
            AlarmManager.INTERVAL_FIFTEEN_MINUTES, pi)
    }
}

class SyncReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val pending = goAsync()
        val app = c.applicationContext
        Thread {
            try { NotionSync.sync(app); Mind.housekeeping(app); if (WakeLines.due(app) || Prefs.later(app).length() > 0) CatchUpJob.schedule(app) } finally { pending.finish() }
        }.start()
    }
}
