package com.alef.wakecall

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Archive of call transcripts: list → tap a call → chat bubbles. */
class CallHistoryActivity : Activity() {

    private val bg = Color.parseColor("#0E1013")
    private val card = Color.parseColor("#181B20")
    private val fg = Color.parseColor("#F1F3F4")
    private val sub = Color.parseColor("#9AA0A6")
    private val green = Color.parseColor("#2E9D5B")
    private lateinit var list: LinearLayout
    private lateinit var title: TextView
    private var showingOne = false
    private val fmt get() = SimpleDateFormat("EEE d MMM, HH:mm", Locale.US)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg; window.navigationBarColor = bg
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); setPadding(dp(16), dp(24), dp(16), dp(16))
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@CallHistoryActivity).apply {
                text = "‹"; textSize = 30f; setTextColor(sub); setPadding(dp(4), 0, dp(14), 0)
                setOnClickListener { onBack() }
            })
            title = TextView(this@CallHistoryActivity).apply {
                textSize = 22f; setTextColor(fg); typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            addView(title)
        })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(12), 0, dp(12)) }
        root.addView(ScrollView(this).apply { addView(list) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        showList()
    }

    private fun modeName(m: String) = when (m) {
        Scheduler.MODE_WAKE -> "Wake-up"
        Scheduler.MODE_PLANNED -> "Planned check-in"
        Scheduler.MODE_CHECK -> "Random check-in"
        else -> "You called"
    }

    private fun showList() {
        showingOne = false
        title.text = "Call history"
        list.removeAllViews()
        val log = Prefs.callLog(this)
        if (log.length() == 0) {
            list.addView(TextView(this).apply {
                text = "No calls saved yet. Every call's transcript lands here after it ends."
                setTextColor(sub); textSize = 15f; setPadding(dp(8), dp(8), dp(8), dp(8))
            }); return
        }
        for (i in log.length() - 1 downTo 0) {
            val o = log.getJSONObject(i)
            val preview = o.optString("text").lines().firstOrNull { it.isNotBlank() }?.substringAfter(": ")?.take(70) ?: ""
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(card, 16)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setOnClickListener { showOne(o) }
                addView(TextView(this@CallHistoryActivity).apply {
                    text = "${fmt.format(Date(o.optLong("t")))}  ·  ${modeName(o.optString("mode"))}"
                    setTextColor(fg); textSize = 15f; typeface = android.graphics.Typeface.DEFAULT_BOLD
                })
                addView(TextView(this@CallHistoryActivity).apply {
                    text = preview; setTextColor(sub); textSize = 13.5f; maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8) })
        }
    }

    private fun showOne(o: JSONObject) {
        showingOne = true
        title.text = "${fmt.format(Date(o.optLong("t")))} · ${modeName(o.optString("mode"))}"
        title.textSize = 16f
        list.removeAllViews()
        // Lines look like "Alef: …" or "Voice: …" / "Claude: …"; continuation lines join the previous bubble.
        val turns = mutableListOf<Pair<Int, StringBuilder>>() // 1 = him, 0 = Claude, 2 = system note
        o.optString("text").lines().forEach { line ->
            val me = line.startsWith("Alef:")
            val other = line.startsWith("Voice:") || line.startsWith("Claude:")
            when {
                me || other -> turns.add((if (me) 1 else 0) to StringBuilder(line.substringAfter(":").trim()))
                line.trim().startsWith("[") -> turns.add(2 to StringBuilder(line.trim().trim('[', ']')))
                line.isNotBlank() && turns.isNotEmpty() -> turns.last().second.append(" ").append(line.trim())
            }
        }
        turns.forEach { (kind, t) ->
            if (kind == 2) {
                list.addView(TextView(this).apply {
                    text = t.toString(); textSize = 13f; setTextColor(Color.parseColor("#7FD1B9"))
                    gravity = Gravity.CENTER; setPadding(dp(8), dp(10), dp(8), dp(4))
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                return@forEach
            }
            val me = kind == 1
            list.addView(TextView(this).apply {
                text = t.toString(); textSize = 15f; setLineSpacing(0f, 1.15f); setTextIsSelectable(true)
                setTextColor(if (me) Color.WHITE else fg)
                background = rounded(if (me) green else Color.parseColor("#1E2229"), 18)
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = if (me) Gravity.END else Gravity.START
                topMargin = dp(6)
                if (me) leftMargin = dp(48) else rightMargin = dp(48)
            })
        }
        if (turns.isEmpty()) list.addView(TextView(this).apply { text = o.optString("text"); setTextColor(fg) })
    }

    private fun onBack() { if (showingOne) { title.textSize = 22f; showList() } else finish() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = onBack()
}
