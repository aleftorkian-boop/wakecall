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
                    text = "Manager"; textSize = 22f; setTextColor(fg); typeface = android.graphics.Typeface.DEFAULT_BOLD
                })
                addView(TextView(this@ManagerChatActivity).apply {
                    text = "Claude · sees your list, tasks, plan and calls"; textSize = 12f; setTextColor(sub)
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
            this.text = text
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
            val reply = Claude.chat(app, systemPrompt(app), msgs, 700)
            main.post { onReply(thinking, reply) }
        }.start()
    }

    private fun onReply(view: TextView, reply: String) {
        busy = false
        if (reply.startsWith("[ERROR]")) { view.text = "Couldn't reach Claude: ${reply.removePrefix("[ERROR]").trim()}"; return }
        val at = reply.indexOf(Report.MARK)
        val shown = (if (at >= 0) reply.substring(0, at) else reply).trim().removeSuffix("```").trim()
        view.text = shown.ifBlank { "Done." }
        save("assistant", view.text.toString())
        if (at >= 0) {
            val parsed = Report.parse(reply)
            if (parsed != null) {
                if (Report.needsPermission(parsed)) askPermission(parsed)
                else applyNow(parsed)
            }
        }
        scrollDown()
    }

    private fun applyNow(p: Report.Parsed) {
        Report.apply(this, p)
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

    private fun systemPrompt(c: android.content.Context): String {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm, EEEE", Locale.US).format(Date())
        val list = Prefs.respList(c).joinToString(",") { JSONObject.quote(it) }
        return """
You are Claude, Alef's accountability manager inside WakeCall, now chatting by text (the phone calls are done by a voice agent that follows your briefs).
Short and efficient: usually 1-2 sentences, no filler, no lectures, not cheerful. ${listOf("Relaxed and friendly.", "Calm and warm, on his side; dry humour now and then.", "Firm and minimal.")[Prefs.tone(c)]} Match his language (English/Persian/Turkish).
Current time: $now.

${Manager.packet(c, "chat")}

If he asks to change something, or clearly reports a change (finished, started, dropped, a new deadline, a call he wants), apply it by ending your reply with a block exactly like:
${Report.MARK}
{"responsibilities":[...full updated list...],"tasks":[{"t":"...","due":"...","done":false}],"plan":"...","add_calls":[{"in_min":30,"why":"...","asked":true}]}
Include ONLY the fields that change. responsibilities/tasks replace the whole list. Current responsibilities as JSON: [$list]
Calls:
- To ADD a call use "add_calls" (keeps existing calls). Give time as "in_min" (minutes from now) or "at":"yyyy-MM-dd HH:mm".
- If HE asks to be called (any time, any reason, even "in 1 minute" or at night), always do it and set "asked":true. His own requests ignore the allowed hours.
- Calls you suggest yourself must fall between ${Prefs.checkStart(c)}:00 and ${Prefs.checkEnd(c)}:00 and have "asked":false.
- Settings: you may change any setting with a "settings" object; the app asks him to Allow/Deny first. Only include what changes:
  "settings":{"wake_on":true,"wake_time":"HH:mm","planned_on":true,"random_on":true,"random_per_day":2,"hours":"10-22","voice":"Kore|Puck|Charon|Fenrir|Aoede|Zephyr|Orus|Leda","lang":"en|tr|fa","tone":"soft|balanced|strict","interrupt":true}
  Only change settings when he asks or clearly agrees. You can never see or change API keys.
- "Wake me up at X" (one time) = an add_calls entry with "type":"wake" and "asked":true. It rings as a real wake-up call.
- "Wake me every day at X" / turning the daily wake-up on or off = "wake_daily":{"on":true,"time":"HH:mm"} (or {"on":false}).
- To cancel or move calls, use "calls" with the FULL new list of upcoming calls (same format), which replaces the queue.
Never output the block when nothing changes. Don't lecture him about sleep when he asks for a call; just schedule it (one short remark at most).
""".trim()
    }
}
