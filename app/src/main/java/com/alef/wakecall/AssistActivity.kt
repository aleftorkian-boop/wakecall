package com.alef.wakecall

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Hold the side key (Athena as the phone's assistant): a quiet sheet over whatever is open. No call.
 * Everything on it except typed questions comes from the phone itself, so it works without internet.
 */
class AssistActivity : Activity() {

    private lateinit var body: LinearLayout
    private lateinit var scroll: android.widget.ScrollView
    private lateinit var input: EditText
    private lateinit var inputRow: View
    private var reply: Talk.Reply? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Prefs.apiKey(this).isBlank() && Prefs.tasks(this) == "[]") {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish(); return
        }
        setShowWhenLocked(true)
        val panel = Ui.sheet(this)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Shrinks and scrolls when the keyboard is open or the answer is long.
        scroll = android.widget.ScrollView(this).apply { addView(body); isVerticalScrollBarEnabled = false }
        panel.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        inputRow = buildInput()
        panel.addView(inputRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
    }

    override fun onResume() { super.onResume(); if (::body.isInitialized) render() }

    private fun dp(v: Int) = Ui.dp(this, v)
    private fun locked() = getSystemService(KeyguardManager::class.java).isDeviceLocked

    // ---------- screen ----------

    private fun render() {
        body.removeAllViews()
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val lock = locked()
        head.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(Ui.text(context, SimpleDateFormat("EEE d MMM, HH:mm", Locale.US).format(Date()), 13f, Ui.SAND))
            addView(Ui.text(context, if (lock) "Locked" else Answers.headline(context), 25f, Ui.FG, true))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.visibility = if (lock) View.GONE else View.VISIBLE
        if (lock) {
            // His day is nobody else's business.
            body.addView(head)
            Ui.gap(body, 16)
            body.addView(Ui.pill(this, "Unlock to see your day", Ui.GOLD, Ui.BG) {
                getSystemService(KeyguardManager::class.java).requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() { render() }
                })
            }, full(56))
            return
        }
        head.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_call); contentDescription = "Call Athena"; scaleType = ImageView.ScaleType.CENTER
            background = Ui.ripple(Ui.rounded(context, Color.TRANSPARENT, 24, Ui.EDGE)); setOnClickListener { call() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        body.addView(head)

        val n = Review.count(this)
        Ui.gap(body, 16)
        if (n > 0) body.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(58); setPadding(dp(20), 0, dp(20), 0)
            background = Ui.ripple(Ui.rounded(context, Ui.GOLD, 20))
            addView(Ui.text(context, "Review with Athena", 17f, Ui.BG, true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.text(context, "$n to go over", 15f, Ui.BG))
            setOnClickListener { startActivity(Intent(context, ReviewActivity::class.java)); finish() }
        }, full(58))

        val today = Answers.day(0); val nowMin = java.util.Calendar.getInstance().let { it.get(java.util.Calendar.HOUR_OF_DAY) * 60 + it.get(java.util.Calendar.MINUTE) }
        val next = Tasks.open(this).filter { it.day == null || it.day!! > today || (it.day == today && (it.min ?: 1440) > nowMin) }
            .sortedBy { it.due.ifBlank { "9" } }.take(4)
        if (next.isNotEmpty()) {
            body.addView(Ui.text(this, "Coming up", 14f, Ui.SUB).apply { setPadding(0, dp(16), 0, dp(2)) })
            next.forEach { body.addView(row(it)) }
        }

        reply?.let { r ->
            body.addView(Ui.text(this, r.text, 16f, Ui.FG).apply { setPadding(0, dp(16), 0, 0); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE; maxLines = 9 })
            if (r.note.isNotBlank()) body.addView(Ui.text(this, r.note, 13f, Ui.GOLD).apply { setPadding(0, dp(4), 0, 0) })
            r.change?.let { ch ->
                body.addView(Ui.text(this, ch.label, 15f, Ui.LILAC).apply { setPadding(0, dp(6), 0, dp(8)) })
                body.addView(LinearLayout(this).apply {
                    addView(Ui.pill(context, "Yes", Ui.ACCENT, Ui.BG, 16f) { reply = Talk.Reply(ch.apply(context)); render() }, LinearLayout.LayoutParams(0, dp(48), 1f))
                    addView(Ui.pill(context, "No", null, Ui.FG, 16f) { reply = null; render() }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(8) })
                })
            }
        }

        Ui.gap(body, 14)
        body.addView(LinearLayout(this).apply {
            fun chip(t: String, f: () -> Unit) = addView(Ui.pill(context, t, null, Color.parseColor("#D6D3F5"), 14f, f),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).apply { rightMargin = dp(8) })
            chip("What now?") { reply = Talk.Reply(Answers.now(context)); render() }
            chip("Tomorrow") { reply = Talk.Reply(Answers.forDay(context, 1)); render() }
            chip(if (Prefs.callStop(context) == Calls.ON) "Stop calls" else "Calls: off") { stopCalls(this@AssistActivity) { render() } }
        })
        if (reply != null) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun full(h: Int) = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(h))

    private fun row(t: Tasks.T): View {
        var done = false
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(52); isClickable = true; isFocusable = true
            val dot = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER }
            val label = Ui.text(context, t.text, 16f, Ui.FG).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            fun paint() {
                dot.background = Ui.rounded(context, if (done) Ui.ACCENT else Color.TRANSPARENT, 12, Ui.ACCENT)
                dot.setImageResource(if (done) R.drawable.ic_check else 0)
                label.setTextColor(if (done) Ui.SUB else Ui.FG)
                label.paintFlags = if (done) label.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG else label.paintFlags and android.graphics.Paint.STRIKE_THRU_TEXT_FLAG.inv()
                contentDescription = t.text + (if (done) ", done" else "")
            }
            addView(dot, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(14) })
            addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.text(context, nice(t), 14f, Ui.LILAC).apply { setPadding(dp(10), 0, 0, 0) })
            paint()
            setOnClickListener { done = !done; Tasks.setDone(context, t.text, done); paint() }
        }
    }

    private fun nice(t: Tasks.T): String {
        val d = t.day ?: return t.due.take(14)
        val time = t.min?.let { Logic.hm(it) } ?: ""
        val name = when (d) { Answers.day(0) -> ""; else -> try { SimpleDateFormat("EEE", Locale.US).format(SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(d)!!) } catch (_: Exception) { d } }
        return "$name $time".trim().ifBlank { "Today" }
    }

    // ---------- writing ----------

    private fun buildInput(): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), dp(4), dp(4), dp(4))
        background = Ui.rounded(context, Ui.BG, 28)
        input = EditText(context).apply {
            hint = "Type to Athena"; setHintTextColor(Ui.SUB); setTextColor(Ui.FG); textSize = 16f; background = null
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
        }
        addView(input, LinearLayout.LayoutParams(0, dp(48), 1f))
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_send); contentDescription = "Send"; scaleType = ImageView.ScaleType.CENTER
            background = Ui.ripple(Ui.rounded(context, Ui.ACCENT, 24)); setOnClickListener { send() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
    }

    private fun send() {
        val t = input.text.toString().trim()
        if (t.isBlank() || busy) return
        busy = true
        input.setText("")
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        Nudge.answered(this)
        reply = Talk.Reply(if (Offline.online(this)) "…" else if (LocalBrain.installed(this)) "No internet. Thinking on the phone…" else "…"); render()
        val app = applicationContext
        Thread {
            val r = try { Talk.ask(app, t) } catch (_: Exception) { Talk.Reply("Something went wrong. Try again.") }
            runOnUiThread { busy = false; reply = r; if (!isDestroyed) render() }
        }.start()
    }

    private fun call() {
        val i = if (Prefs.geminiKey(this).isNotBlank()) { Manager.prefetch(this, Scheduler.MODE_CALL); Intent(this, LiveCallActivity::class.java) }
            else Intent(this, CallActivity::class.java)
        startActivity(i.putExtra("mode", Scheduler.MODE_CALL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish()
    }

    companion object {
        /** The same choice everywhere: in the sheet and in settings. */
        fun stopCalls(a: Activity, after: () -> Unit) {
            val labels = arrayOf("Calls on", "Only wake-ups may ring", "Nothing may ring, wake-ups too")
            AlertDialog.Builder(a, R.style.AthenaDialog).setTitle("Calls")
                .setSingleChoiceItems(labels, Prefs.callStop(a)) { d, i -> d.dismiss(); Calls.setStop(a, i); warn(a, i); after() }
                .setNegativeButton("Cancel", null).show()
        }

        private fun warn(a: Activity, level: Int) {
            val ring = Calls.canRing(a)
            val risk = Mind.issues(a).firstOrNull { it.key.endsWith("nowake") }?.text
            AlertDialog.Builder(a, R.style.AthenaDialog).setTitle(if (ring.isEmpty()) "Nothing will ring" else "This can still ring")
                .setMessage((if (ring.isEmpty()) "Texts still arrive, quietly. Your plan is kept." else ring.joinToString("\n") { "• $it" }) +
                    (if (level == Calls.OFF && risk != null) "\n\nCareful: $risk." else if (level == Calls.OFF) "\n\nThat includes your alarm. Set your own if you need to get up." else ""))
                .setPositiveButton("OK", null).show()
        }
    }
}
