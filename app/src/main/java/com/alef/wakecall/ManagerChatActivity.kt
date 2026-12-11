package com.alef.wakecall

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Text chat with Claude, the manager. It can update the system with a WAKECALL-UPDATE block. */
class ManagerChatActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private var busy = false

    private val bg = Color.parseColor("#0E1013")
    private val fg = Color.parseColor("#F1F3F4")
    private val sub = Color.parseColor("#9AA0A6")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(14), dp(24), dp(14), dp(14))
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@ManagerChatActivity).apply {
                text = "‹"; textSize = 30f; setTextColor(sub); setPadding(dp(4), 0, dp(14), 0)
                setOnClickListener { finish() }
            })
            addView(LinearLayout(this@ManagerChatActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@ManagerChatActivity).apply {
                    text = "Athena"; textSize = 22f; setTextColor(fg); typeface = android.graphics.Typeface.DEFAULT_BOLD
                })
                addView(TextView(this@ManagerChatActivity).apply {
                    text = "Planning chat · sees your list, tasks, plan and calls"; textSize = 12f; setTextColor(sub)
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@ManagerChatActivity).apply {
                text = "Clear"; textSize = 14f; setTextColor(sub); setPadding(dp(12), dp(6), dp(4), dp(6))
                setOnClickListener {
                    Prefs.setMgrChat(this@ManagerChatActivity, JSONArray()); list.removeAllViews(); showEmpty()
                }
            })
        })

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(12), 0, dp(12)) }
        scroll = ScrollView(this).apply { addView(list) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        input = EditText(this).apply {
            hint = "Message the manager…"
            setHintTextColor(sub); setTextColor(fg); textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 5
            background = rounded(Color.parseColor("#181B20"), 22)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            imeOptions = EditorInfo.IME_ACTION_SEND
        }
        bar.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(TextView(this).apply {
            text = "➤"; textSize = 20f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#2E9D5B")) }
            setOnClickListener { send() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { leftMargin = dp(8) })
        root.addView(bar)
        setContentView(root)

        val appCtx = applicationContext
        if (Prefs.pendingReviews(appCtx).isNotEmpty()) Thread { Manager.retryPending(appCtx) }.start()
        val history = Prefs.mgrChat(this)
        if (history.length() == 0) showEmpty()
        for (i in 0 until history.length()) {
            val o = history.getJSONObject(i)
            bubble(o.optString("r"), o.optString("t"))
        }
        scrollDown()
    }

    private fun showEmpty() {
        list.addView(TextView(this).apply {
            tag = "empty"
            text = "Ask me anything about your week, or tell me what changed:\n\n" +
                "• \"I finished the Hamasé cover\"\n• \"Call me at 15:00 to check MED321\"\n• \"What should I do tonight?\""
            setTextColor(sub); textSize = 14f; setPadding(dp(8), dp(8), dp(8), dp(8))
        })
    }

    private fun bubble(role: String, text: String): TextView {
        list.findViewWithTag<View>("empty")?.let { list.removeView(it) }
        val me = role == "user"
        val tv = TextView(this).apply {
            this.text = pretty(text)
            textSize = 15.5f
            setTextColor(if (me) Color.WHITE else fg)
            setLineSpacing(0f, 1.15f)
            setTextIsSelectable(true)
            background = rounded(Color.parseColor(if (me) "#2E9D5B" else "#1E2229"), 18)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (me) Gravity.END else Gravity.START
            topMargin = dp(6)
            if (me) leftMargin = dp(48) else rightMargin = dp(48)
        }
        list.addView(tv, lp)
        return tv
    }

    /** **bold** → real bold, so markdown never shows as asterisks. */
    private fun pretty(t: String): CharSequence {
        val sb = android.text.SpannableStringBuilder()
        var i = 0
        val re = Regex("""\*\*(.+?)\*\*""")
        for (m in re.findAll(t)) {
            sb.append(t.substring(i, m.range.first))
            val s0 = sb.length
            sb.append(m.groupValues[1])
            sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), s0, sb.length, 0)
            i = m.range.last + 1
        }
        sb.append(t.substring(i))
        return sb
    }

    /** Everything an update can touch, to tell whether it really changed anything. */
    private fun snapshot(c: android.content.Context): String = listOf(
        Prefs.tasks(c), Prefs.plan(c), Prefs.plannedCalls(c).toString(), Prefs.respList(c).toString(),
        Prefs.scheduleText(c), Prefs.weeklyText(c), Prefs.goals(c).toString(), Prefs.masterPlan(c),
        Prefs.absences(c).toString(), Prefs.notes(c), Prefs.ledger(c), Prefs.quietUntil(c).toString(),
        Report.settingsSummary(c), Prefs.calIgnore(c).toString()
    ).joinToString("\u0001")

    private fun note(text: String) {
        list.addView(TextView(this).apply {
            this.text = text; textSize = 12.5f; setTextColor(Color.parseColor("#7FD1B9"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
        })
    }

    private fun scrollDown() = scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }

    private fun save(role: String, text: String) {
        val a = Prefs.mgrChat(this)
        a.put(JSONObject().put("r", role).put("t", text))
        Prefs.setMgrChat(this, a)
    }

    private fun send() {
        val text = input.text.toString().trim()
        if (text.isBlank() || busy) return
        if (Prefs.apiKey(this).isBlank()) { note("Add your Claude API key in ⚙ first."); return }
        input.setText("")
        bubble("user", text); save("user", text)
        val thinking = bubble("assistant", "…")
        scrollDown()
        busy = true

        val app = applicationContext
        val hist = Prefs.mgrChat(this)
        val msgs = mutableListOf<Pair<String, String>>()
        for (i in maxOf(0, hist.length() - 12) until hist.length()) {
            val o = hist.getJSONObject(i)
            msgs.add((if (o.optString("r") == "user") "user" else "assistant") to o.optString("t"))
        }
        while (msgs.isNotEmpty() && msgs.first().first != "user") msgs.removeAt(0)

        Thread {
            val reply = Claude.chat(app, systemPrompt(app), msgs, 1500)
            main.post { onReply(thinking, reply) }
        }.start()
    }

    private fun onReply(view: TextView, reply: String) {
        busy = false
        if (reply.startsWith("[ERROR]")) { view.text = "Couldn't reach Claude: ${reply.removePrefix("[ERROR]").trim()}"; return }
        val stopAt = reply.indexOf(Claude.STOP_TAG)
        if (stopAt >= 0) note("⚠ Claude's reply ended early (" + reply.substring(stopAt + Claude.STOP_TAG.length).trim() + "). Ask again or send this to Claude chat.")
        val reply = if (stopAt >= 0) reply.substring(0, stopAt).trim() else reply
        val at = reply.indexOf(Report.MARK)
        val shown = (if (at >= 0) reply.substring(0, at) else reply).trim().removeSuffix("```").trim()
        view.text = pretty(shown.ifBlank { "Done." })
        save("assistant", shown.ifBlank { "Done." })
        if (at >= 0) {
            val parsed = Report.parse(reply)
            if (parsed != null) {
                if (Report.needsPermission(parsed)) askPermission(parsed)
                else applyNow(parsed)
            } else {
                note("⚠ The manager tried to make a change but the update was unreadable. Nothing was changed — ask again.")
                save("assistant", "[The update block in my last reply was invalid; nothing was applied.]")
            }
        } else if (shown.split(Regex("(?<=[.!?])\\s+")).filter { !it.trim().endsWith("?") }.joinToString(" ").let { claims -> Regex("^\\s*done\\b|\\b(I'?ve|I have|I'll|I will|I)\\s+(just\\s+)?(added|set|scheduled|updated|moved|cancel+ed|removed|booked|saved|changed)\\b",
                RegexOption.IGNORE_CASE).containsMatchIn(claims) }) {
            // It claims an action but sent no update: say so instead of pretending.
            note("⚠ Nothing was changed — the manager didn't send an update. Ask again.")
            save("assistant", "[I said it was done but sent no update block, so nothing changed.]")
        }
        scrollDown()
    }

    private fun applyNow(p: Report.Parsed) {
        val before = snapshot(this)
        Report.apply(this, p)
        if (snapshot(this) == before) {
            // e.g. "dropped the 14:50 call" when no such call existed.
            note("⚠ That update matched nothing — nothing actually changed.")
            save("assistant", "[My last update changed nothing (e.g. the call or item I named didn't exist). I must not claim it.]")
            scrollDown(); return
        }
        NotionSync.syncAsync(this)
        note("✓ Updated — " + p.summary.replace("\n", " · "))
        scrollDown()
    }

    /** Settings changes only with his OK; the rest of the update applies either way. */
    private fun askPermission(p: Report.Parsed) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Manager wants to change")
            .setMessage(p.summary)
            .setCancelable(false)
            .setPositiveButton("Allow") { _, _ -> applyNow(p) }
            .setNegativeButton("Deny") { _, _ ->
                val rest = Report.withoutSettings(p)
                if (rest != null) applyNow(rest)
                note("✗ Settings change declined")
                save("assistant", "[He declined the settings change: ${p.summary.replace("\n", "; ")}]")
                scrollDown()
            }
            .show()
    }

    private fun systemPrompt(c: android.content.Context): String = Manager.chatSystem(c)
}
