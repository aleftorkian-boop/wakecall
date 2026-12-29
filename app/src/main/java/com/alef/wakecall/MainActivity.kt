package com.alef.wakecall

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private val bg = Color.parseColor("#0C0D16")
    private val card = Color.parseColor("#161728")
    private val line = Color.parseColor("#25263B")
    private val fg = Color.parseColor("#F1F0F8")
    private val sub = Color.parseColor("#9C9BB5")
    private val gold = Color.parseColor("#E8C07A")
    private val tabBg = Color.parseColor("#10111C")
    private val green = Color.parseColor("#2E9D5B")
    private val amber = Color.parseColor("#F2B84B")
    private val accent = Color.parseColor("#9B8CFF")

    private lateinit var content: LinearLayout
    private var previewTts: TextToSpeech? = null

    private val languages = listOf("en-US" to "English", "tr-TR" to "Türkçe", "fa-IR" to "فارسی")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Watchdog.scrubNotes(this)
        Prefs.migrateV11(this)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(26), dp(18), dp(28))
        }
        content.background = android.graphics.drawable.LayerDrawable(arrayOf(
            android.graphics.drawable.ColorDrawable(bg),
            GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#1C1842"), Color.parseColor("#13122E"), bg)))).apply {
            setLayerGravity(1, Gravity.TOP or Gravity.FILL_HORIZONTAL); setLayerHeight(1, dp(760))
        }
        content.minimumHeight = resources.displayMetrics.heightPixels
        scroll = ScrollView(this).apply { setBackgroundColor(bg); isFillViewport = true; addView(content) }
        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(tabBg)
            setPadding(0, dp(4), 0, dp(8))
        }
        window.navigationBarColor = tabBg
        window.statusBarColor = Color.parseColor("#1C1842")
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(View(this@MainActivity).apply { setBackgroundColor(line) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
            addView(tabBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Widget "Call" button
        if (intent?.getStringExtra("action") == "call") { intent.removeExtra("action"); callNow() }
        Widgets.refresh(this)
        Watchdog.schedule(this)
        NotionSync.syncAsync(this)
        val app = applicationContext
        // A review that failed before this version existed: queue the latest call for a retry.
        if (Prefs.pendingReviews(app).isEmpty() && Prefs.lastReview(app).startsWith("failed")) {
            val log = Prefs.callLog(app)
            if (log.length() > 0) Prefs.setPendingReviews(app, listOf(log.getJSONObject(log.length() - 1).optLong("t")))
        }
        if (Prefs.pendingReviews(app).isNotEmpty()) Thread { Manager.retryPending(app); runOnUiThread { render() } }.start()
        Thread { Mind.check(app); Mind.housekeeping(app); runOnUiThread { if (!isFinishing) render() } }.start()
        // Plan the day once, if no wake-up call did it (from 9:00).
        if (java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) >= 9 &&
            Prefs.dayPlanned(app) != SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()))
            Thread { Brain.planDayIfNeeded(app); runOnUiThread { render() } }.start()
        animateIn = true
        render()
        ticker.removeCallbacks(tick); ticker.postDelayed(tick, 60_000L)
    }

    override fun onPause() {
        ticker.removeCallbacks(tick)
        super.onPause()
    }

    /** Keeps "the move" and its countdown current while the home screen is open. */
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (tab == 0 && !settingsOpen) render()
            ticker.postDelayed(this, 60_000L)
        }
    }
    private var animateIn = false

    override fun onDestroy() {
        previewTts?.shutdown()
        super.onDestroy()
    }

    // ---------- screen ----------

    private var settingsOpen = false
    private var tab = 0
    private var planOpen = false
    private lateinit var scroll: ScrollView
    private lateinit var tabBar: LinearLayout
    private val timeFmt get() = SimpleDateFormat("EEE HH:mm", Locale.US)

    private fun render() {
        content.removeAllViews()
        tabBar.visibility = if (settingsOpen) View.GONE else View.VISIBLE
        if (settingsOpen) renderSettings()
        else {
            when (tab) { 0 -> renderToday(); 1 -> renderTasks(); 2 -> renderLife(); else -> renderLog() }
            buildTabs()
        }
        if (animateIn) { animateIn = false; staggerIn() }
    }

    /** Cards rise and fade in, one after another. */
    private fun staggerIn() {
        for (i in 0 until content.childCount) {
            val v = content.getChildAt(i)
            v.alpha = 0f; v.translationY = dp(18).toFloat()
            v.animate().alpha(1f).translationY(0f).setStartDelay(i * 55L).setDuration(380L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
        }
    }

    /** Slight shrink while pressed — the click still goes through. */
    private fun View.pressable(): View {
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90L).start()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(160L).start()
            }
            false
        }
        return this
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (settingsOpen) { settingsOpen = false; render() }
        else if (tab != 0) { tab = 0; render() }
        else super.onBackPressed()
    }

    private fun topBar(title: String, icon: String, onIcon: () -> Unit) {
        content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text(title, 30f, fg, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(text(icon, 24f, sub).apply {
                setPadding(dp(14), dp(6), dp(4), dp(6))
                setOnClickListener { onIcon() }
            })
        })
    }

    // ---------- home ----------

    // ---------- tabs ----------

    private fun buildTabs() {
        tabBar.removeAllViews()
        val open = allTasks().count { !it.third }
        listOf("⌂" to "Today", "✓" to "Tasks${if (open > 0) " $open" else ""}", "◎" to "Life", "≡" to "Log")
            .forEachIndexed { i, (icon, label) ->
                val on = i == tab
                tabBar.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(0, dp(6), 0, dp(6))
                    isClickable = true
                    setOnClickListener { if (tab != i) { tab = i; animateIn = true; render(); scroll.scrollTo(0, 0) } }
                    addView(text(icon, 20f, if (on) accent else sub).apply { gravity = Gravity.CENTER })
                    addView(text(label, 12f, if (on) accent else sub, bold = on).apply { gravity = Gravity.CENTER })
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
    }

    private fun pageTitle(t: String, subtitle: String? = null) {
        content.addView(text(t, 28f, fg, bold = true))
        subtitle?.let { content.addView(text(it, 14f, sub).apply { setPadding(0, dp(2), 0, dp(6)) }) }
    }

    private fun greeting(): String {
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return when (h) {
            in 5..11 -> "Morning, Alef. One move at a time."
            in 12..16 -> "Afternoon, Alef. Stay on the line."
            in 17..22 -> "Evening, Alef. Finish strong."
            else -> "Up late again, Alef."
        }
    }

    // ---------- Today ----------

    private fun renderToday() {
        // Header: owl emblem with a breathing glow, gradient wordmark
        content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(emblem(), LinearLayout.LayoutParams(dp(60), dp(60)).apply { rightMargin = dp(14) })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(greeting(), 13f, Color.parseColor("#CDBB8E")))
                addView(text("ATHENA", 30f, fg, bold = true).apply {
                    letterSpacing = 0.28f
                    addOnLayoutChangeListener { v, l, _, r, _, _, _, _, _ ->
                        (v as TextView).paint.shader = android.graphics.LinearGradient(0f, 0f, (r - l).toFloat(), 0f,
                            intArrayOf(Color.parseColor("#F1EEFF"), Color.parseColor("#B9B2F5"), gold), null,
                            android.graphics.Shader.TileMode.CLAMP)
                    }
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(text("⚙", 24f, sub).apply {
                setPadding(dp(14), dp(6), dp(4), dp(6)); setOnClickListener { settingsOpen = true; render() }
            })
        })

        // The move: what to do now (or next), straight from today's plan
        val upcoming = upcomingCalls()
        val next = upcoming.firstOrNull()
        content.addView(moveCard(next), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })

        // Actions
        content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            fun pill(label: String, textColor: Int, back: android.graphics.drawable.Drawable, onClick: () -> Unit) =
                TextView(this@MainActivity).apply {
                    text = label; textSize = 16f; setTextColor(textColor); typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER; background = back; setOnClickListener { onClick() }
                }.pressable()
            addView(pill("📞  Call", Color.WHITE, GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#9183FF"), Color.parseColor("#5B4BDB"))).apply { cornerRadius = dp(27).toFloat() }) { callNow() },
                LinearLayout.LayoutParams(0, dp(54), 1f).apply { rightMargin = dp(5) })
            addView(pill("⚔  Spar", gold, rounded(card, 27).apply { setStroke(dp(1), Color.parseColor("#66E8C07A")) }) { sparNow() },
                LinearLayout.LayoutParams(0, dp(54), 1f).apply { leftMargin = dp(5); rightMargin = dp(5) })
            addView(pill("💬  Chat", fg, rounded(card, 27).apply { setStroke(dp(1), line) }) {
                startActivity(Intent(this@MainActivity, ManagerChatActivity::class.java))
            }, LinearLayout.LayoutParams(0, dp(54), 1f).apply { leftMargin = dp(5) })
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })

        statusChips()?.let { content.addView(it, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) }) }

        if (needsSetup()) setupCard()
        alerts()

        // Now + free time
        val (nowLine, freeLine) = Schedule.todaySummary(this)
        cardOf(section("Your day", "Week ›") { showWeek() }, note(nowLine),
            text("Free: " + freeLine.ifBlank { "nothing left today" }, 13f, sub).apply { setPadding(dp(16), 0, dp(16), dp(14)) })

        // Later calls
        if (upcoming.size > 1) cardOf(*(listOf<View>(section("Later")) + upcoming.drop(1).take(3).map { (t, why) ->
            row(timeFmt.format(Date(t)), Logic.cleanReason(why)) {}
        }).toTypedArray())

        // Study: one next thing + where he stands (not the whole mountain)
        Study.next(this, 1).firstOrNull()?.let { l ->
            val what = when (l.status) { "studied" -> "Review"; "missed" -> "Catch up"; else -> "Study" }
            val verdict = Study.summary(this).substringAfterLast("→ ").trim()
            cardOf(section("Study", "Lectures ›") { showLectures() },
                row("$what: ${l.title}", "✓") { Study.set(this, l.key, if (l.status == "studied") "reviewed" else "studied"); render() },
                note("MED305: $verdict"))
        }

        // Up next: top open tasks
        val open = allTasks().filter { !it.third }
        if (open.isNotEmpty()) {
            val rows = mutableListOf<View>(section("Up next", "All ›") { tab = 1; render(); scroll.scrollTo(0, 0) })
            open.take(3).forEach { (i, label, _) -> rows.add(taskRow(label, false) { confirmTask(i, label, true) }) }
            cardOf(*rows.toTypedArray())
        }

        // Plan (collapsed)
        Prefs.plan(this).takeIf { it.isNotBlank() }?.let { plan ->
            val lines = plan.lines().filter { it.isNotBlank() }
            val short = planOpen || lines.size <= 3
            cardOf(section("Plan", if (lines.size > 3) (if (planOpen) "Less" else "More") else null) { planOpen = !planOpen; render() },
                note(if (short) lines.joinToString("\n") else lines.take(3).joinToString("\n") + " …"))
        }
    }

    private fun hm(min: Int) = "%02d:%02d".format((min / 60) % 24, min % 60)
    private fun dur(min: Int) = if (min >= 60) "${min / 60} h ${min % 60} m" else "$min m"

    /** Owl emblem with a soft glow that slowly breathes. */
    private fun emblem(): View = android.widget.FrameLayout(this).apply {
        val glow = View(this@MainActivity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = dp(30).toFloat()
                colors = intArrayOf(Color.parseColor("#AA9B8CFF"), Color.parseColor("#339B8CFF"), Color.TRANSPARENT)
            }
        }
        addView(glow, android.widget.FrameLayout.LayoutParams(dp(60), dp(60), Gravity.CENTER))
        addView(android.widget.ImageView(this@MainActivity).apply {
            setImageResource(R.drawable.athena_owl)
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#1F1D3A")) }
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }, android.widget.FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER))
        val breathe = android.animation.ObjectAnimator.ofPropertyValuesHolder(glow,
            android.animation.PropertyValuesHolder.ofFloat(View.ALPHA, 0.35f, 1f),
            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 0.9f, 1.12f),
            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.9f, 1.12f)).apply {
            duration = 2600L; repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.REVERSE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        }
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { breathe.start() }
            override fun onViewDetachedFromWindow(v: View) { breathe.cancel() }
        })
    }

    /** Hero card: the current block with its progress, or the next one with a countdown; the next call underneath. */
    private fun moveCard(next: Pair<Long, String>?): View {
        val nowMin = java.util.Calendar.getInstance().let { it.get(java.util.Calendar.HOUR_OF_DAY) * 60 + it.get(java.util.Calendar.MINUTE) }
        val blocks = try { if (Watchdog.planFresh(this)) Watchdog.todayBlocks(this) else emptyList() } catch (_: Exception) { emptyList() }
        val cur = blocks.firstOrNull { nowMin >= it.first && nowMin < it.second }
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val timedTask = try {
            val a = org.json.JSONArray(Prefs.tasks(this))
            (0 until a.length()).map { a.getJSONObject(it) }
                .filter { it.optString("status") != "done" && it.optString("due").startsWith(today) && it.optString("due").length >= 16 }
                .map { Triple(it.optString("due").substring(11, 13).toInt() * 60 + it.optString("due").substring(14, 16).toInt(), -1, it.optString("task")) }
                .filter { it.first > nowMin }.minByOrNull { it.first }
        } catch (_: Exception) { null }
        val nxt = listOfNotNull(blocks.filter { it.first > nowMin }.minByOrNull { it.first }, timedTask).minByOrNull { it.first }
        var progress: Float? = null
        val (label, title) = when {
            cur != null -> {
                progress = (nowMin - cur.first).toFloat() / (cur.second - cur.first).coerceAtLeast(1)
                "NOW  ·  UNTIL ${hm(cur.second)}  ·  ${dur(cur.second - nowMin).uppercase()} LEFT" to cur.third
            }
            nxt != null -> "NEXT MOVE  ·  ${hm(nxt.first)}  ·  IN ${dur(nxt.first - nowMin).uppercase()}" to nxt.third
            else -> {
                val l = Study.next(this, 1).firstOrNull()
                "NEXT MOVE" to (l?.let { (if (it.status == "missed") "Catch up: " else if (it.status == "studied") "Review: " else "Study: ") + it.title }
                    ?: "Nothing planned — ask Athena for the next move")
            }
        }
        return android.widget.FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#3A2E86"), Color.parseColor("#231D52"), Color.parseColor("#16152C"))).apply {
                cornerRadius = dp(28).toFloat(); setStroke(dp(1), Color.parseColor("#44E8C07A"))
            }
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            addView(android.widget.ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.athena_owl); alpha = 0.09f
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                translationX = dp(34).toFloat(); translationY = dp(30).toFloat()
            }, android.widget.FrameLayout.LayoutParams(dp(170), dp(170), Gravity.END or Gravity.BOTTOM))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(22), dp(20), dp(22), dp(18))
                addView(text(label, 11.5f, gold, bold = true).apply { letterSpacing = 0.12f })
                addView(text(title, 23f, fg, bold = true).apply {
                    setPadding(0, dp(8), 0, 0); maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END
                    setLineSpacing(0f, 1.08f)
                })
                progress?.let { p ->
                    addView(LinearLayout(this@MainActivity).apply {
                        background = rounded(Color.parseColor("#33FFFFFF"), 3)
                        addView(View(this@MainActivity).apply {
                            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                                intArrayOf(Color.parseColor("#B9B2F5"), gold)).apply { cornerRadius = dp(3).toFloat() }
                        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, p.coerceIn(0.02f, 1f)))
                        addView(View(this@MainActivity), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, (1f - p).coerceIn(0f, 0.98f)))
                    }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(5)).apply { topMargin = dp(14) })
                }
                addView(View(this@MainActivity).apply { setBackgroundColor(Color.parseColor("#22FFFFFF")) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply { topMargin = dp(16) })
                val callLine = if (next == null) "No call planned"
                    else "Next call  ${timeFmt.format(Date(next.first))}  ·  " + Logic.cleanReason(next.second)
                addView(text("☎  $callLine", 13.5f, Color.parseColor("#D6D3F5")).apply {
                    setPadding(0, dp(12), 0, 0); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                })
                val q = Prefs.quietUntil(this@MainActivity)
                if (q > System.currentTimeMillis())
                    addView(text("☾  Quiet until ${timeFmt.format(Date(q))}", 13f, amber).apply { setPadding(0, dp(4), 0, 0) })
            })
        }
    }

    /** Small status chips: absences left, next exam, promises kept. */
    private fun statusChips(): View? {
        val chips = mutableListOf<Pair<String, Int>>()
        val red = Color.parseColor("#EF6B6B")
        val okGreen = Color.parseColor("#5FD49A")
        Regex("""(\S+): ([\d.]+) of ([\d.]+) h used, (-?[\d.]+) h left""").findAll(Report.absencesText(this).lines().first()).forEach { m ->
            val left = m.groupValues[4].toDoubleOrNull() ?: return@forEach
            chips.add("${m.groupValues[1]} · ${m.groupValues[4].removeSuffix(".0")} h left" to (if (left <= 1.0) red else if (left <= 3.0) amber else okGreen))
        }
        try {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            Schedule.datedLines(this).filter { it.contains("exam", ignoreCase = true) && it.take(10) >= today }.minOrNull()?.let { e ->
                val days = ((SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(e.take(10))!!.time - SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(today)!!.time) / 86_400_000L).toInt()
                chips.add((if (days == 0) "Exam today" else "Exam · $days d") to (if (days <= 7) amber else Color.parseColor("#B9B2F5")))
            }
        } catch (_: Exception) { }
        Regex("""kept (\d+) of last (\d+)""").find(Brain.pressureText(this))?.let { m ->
            chips.add("Kept ${m.groupValues[1]}/${m.groupValues[2]}" to (if (Prefs.pressure(this) == 2) red else if (Prefs.pressure(this) == 0) okGreen else sub))
        }
        if (chips.isEmpty()) return null
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            chips.take(3).forEachIndexed { i, (t, c) ->
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    background = rounded(Color.parseColor("#1B1C31"), 16).apply { setStroke(dp(1), line) }
                    addView(View(this@MainActivity).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c) } },
                        LinearLayout.LayoutParams(dp(7), dp(7)).apply { rightMargin = dp(6) })
                    addView(text(t, 12.5f, fg).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) leftMargin = dp(4); if (i < chips.size - 1) rightMargin = dp(4)
                })
            }
        }
    }

    /** Things that need him: settings change requests and calls waiting for internet. */
    private fun alerts() {
        if (Prefs.callStop(this) != Calls.ON) cardOf(section("Calls are stopped"),
            row(Calls.label(this), "Change") { AssistActivity.stopCalls(this) { render() } })
        val toReview = Review.count(this)
        if (toReview > 0) cardOf(row("Review with Athena", "$toReview to go over ›") { startActivity(Intent(this, ReviewActivity::class.java)) })
        Prefs.pendingUpdate(this).takeIf { it.isNotBlank() }?.let { raw ->
            val p = Report.parse(Report.MARK + raw)
            if (p != null) cardOf(section("Athena wants to change"), note(p.summary),
                row("Allow", "✓") { Report.apply(this, p); Prefs.setPendingUpdate(this, ""); render() },
                row("Deny", "✗") { Prefs.setPendingUpdate(this, ""); render() })
        }
        Offline.status(this)?.let { st ->
            if (Offline.online(this)) { Offline.deliver(this) }
            else cardOf(section("Missed — no internet"), note("$st. It will ring as soon as you're online."),
                row("Drop it", "✗") { Offline.clear(this); render() })
        }
    }

    private fun showLectures() {
        val ls = Study.lectures(this)
        if (ls.isEmpty()) { Toast.makeText(this, "No lectures in the timetable", Toast.LENGTH_SHORT).show(); return }
        val icon = mapOf("upcoming" to "·", "attended" to "○", "missed" to "✗", "studied" to "◐", "reviewed" to "●")
        val items = ls.map { "${icon[it.status] ?: "·"}  ${it.date.substring(5)}  ${it.title}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Lectures · ✗ missed ○ attended ◐ studied ● reviewed")
            .setItems(items) { _, i ->
                val l = ls[i]
                val opts = arrayOf("attended", "missed", "studied", "reviewed", "upcoming")
                AlertDialog.Builder(this).setTitle(l.title)
                    .setSingleChoiceItems(opts, opts.indexOf(l.status)) { d, j ->
                        Study.set(this, l.key, opts[j]); d.dismiss(); render(); NotionSync.syncAsync(applicationContext)
                    }.show()
            }.setPositiveButton("Close", null).show()
    }

    // ---------- Tasks ----------

    private fun renderTasks() {
        val all = allTasks()
        val open = all.filter { !it.third }
        val done = all.filter { it.third }
        pageTitle("Tasks", "${open.size} open · tap one to finish it")
        val rows = mutableListOf<View>(section("Open"))
        if (open.isEmpty()) rows.add(note("Nothing open. Athena adds tasks from your calls and chats."))
        open.forEach { (i, label, _) -> rows.add(taskRow(label, false) { confirmTask(i, label, true) }) }
        cardOf(*rows.toTypedArray())
        if (done.isNotEmpty()) {
            val d = mutableListOf<View>(section("Done"))
            done.takeLast(8).reversed().forEach { (i, label, _) -> d.add(taskRow(label, true) { confirmTask(i, label, false) }) }
            cardOf(*d.toTypedArray())
        }
    }

    // ---------- Life ----------

    private fun renderLife() {
        pageTitle("Life", "What Athena knows and keeps track of")
        cardOf(section("Goals"), note(Study.goalsText(this)))
        val mp = Prefs.masterPlan(this).lines().filter { it.isNotBlank() }
        cardOf(section("Master plan", if (mp.size > 3) (if (planOpen) "Less" else "All ›") else null) { planOpen = !planOpen; render() },
            note(if (mp.isEmpty()) "(Claude chat writes it via Notion)" else if (planOpen || mp.size <= 3) mp.joinToString("\n") else mp.take(3).joinToString("\n") + " …"))
        cardOf(section("Study", "Lectures ›") { showLectures() }, note(Study.summary(this)),
            note("Next:\n" + Study.nextText(this, 4)))
        val (nowLine, _) = Schedule.todaySummary(this)
        cardOf(section("Schedule"), row("This week", "Open ›") { showWeek() }, note(nowLine))
        Report.absencesText(this).takeIf { it.isNotBlank() }?.let { cardOf(section("Absences"), note(it.trim())) }
        val resp = Prefs.respList(this)
        val respRows = mutableListOf<View>(section("Responsibilities", "+ Add") { editResp(-1) })
        resp.forEachIndexed { i, r -> respRows.add(row(r, "›") { editResp(i) }) }
        if (resp.isEmpty()) respRows.add(note("Empty. Tell Athena on a call, or tap + Add."))
        cardOf(*respRows.toTypedArray())
    }

    // ---------- Log ----------

    private fun renderLog() {
        pageTitle("Log", "Calls, notes and what Athena changed")
        val upcoming = upcomingCalls()
        cardOf(*(listOf<View>(section("Coming up")) + if (upcoming.isEmpty())
            listOf(note("Nothing planned. Athena plans calls after each conversation."))
        else upcoming.map { (t, why) -> row(timeFmt.format(Date(t)), Logic.cleanReason(why)) {} }).toTypedArray())

        cardOf(
            row("Call history", "${Prefs.callLog(this).length()} calls ›") {
                startActivity(Intent(this@MainActivity, CallHistoryActivity::class.java)) },
            row("Call notes", notesSummary()) { showNotes() },
            row("Weekly report", Prefs.weekReport(this).lines().firstOrNull()?.ifBlank { null } ?: "Sundays 20:00") {
                AlertDialog.Builder(this).setTitle("Weekly report")
                    .setMessage(Prefs.weekReport(this).ifBlank { "The first one arrives Sunday at 20:00." })
                    .setPositiveButton("OK", null)
                    .setNeutralButton("Write it now") { _, _ ->
                        Toast.makeText(this, "Writing… (about 30 s)", Toast.LENGTH_SHORT).show()
                        val app = applicationContext
                        Thread { Brain.weeklyReport(app); runOnUiThread { render() } }.start()
                    }.show()
            },
            row("Plan my day now", "Re-plan") {
                Toast.makeText(this, "Planning your day…", Toast.LENGTH_SHORT).show()
                val app = applicationContext
                Thread { Brain.planDayIfNeeded(app, force = true); runOnUiThread { render() } }.start()
            })

        selfCards()

        val log = Prefs.changes(this)
        if (log.length() > 0) {
            val rows = mutableListOf<View>(section("Changes by Athena"))
            for (i in log.length() - 1 downTo maxOf(0, log.length() - 6)) {
                val o = log.getJSONObject(i)
                val label = when (o.optString("k")) {
                    "add" -> "+ ${o.optString("a")}"
                    "remove" -> "− ${o.optString("a")}"
                    else -> "✎ ${o.optString("b")}"
                }
                if (o.optBoolean("undone")) rows.add(row(label, "undone") {})
                else rows.add(row(label, "Undo") { confirmUndo(i, label) })
            }
            cardOf(*rows.toTypedArray())
        }

        cardOf(section("Claude chat bridge"),
            row("Send report to Claude", "Share") { shareReport() },
            row("Import update from Claude", "Paste") { importUpdate() })
    }

    /** Self-check (do all parts agree?) and what she's teaching herself. */
    private fun selfCards() {
        val iss = Mind.issues(this)
        val rows = mutableListOf<View>(section("Self-check", "Check now") {
            Mind.check(this); render()
            Toast.makeText(this, "Checked: ${Mind.issues(this).size} open", Toast.LENGTH_SHORT).show()
        })
        if (iss.isEmpty()) rows.add(note("Schedule, plan, calls and tasks agree."))
        iss.take(4).forEach { rows.add(note("• ${it.text}")) }
        if (iss.size > 4) rows.add(note("+ ${iss.size - 4} more"))
        rows.add(row("Fixed by herself", "${Prefs.fixes(this).lines().count { it.isNotBlank() }} ›") {
            AlertDialog.Builder(this).setTitle("Fixed by herself").setMessage(Prefs.fixes(this).ifBlank { "Nothing yet." })
                .setPositiveButton("OK", null).show()
        })
        cardOf(*rows.toTypedArray())

        val ls = Mind.lessons(this).filter { it.optString("s") == "trial" || it.optString("s") == "kept" }
        val l = mutableListOf<View>(section("What Athena is learning"))
        if (ls.isEmpty()) l.add(note("She reviews her own week on Sunday evening and picks up to 3 lessons to try."))
        ls.forEach { o ->
            l.add(row((if (o.optString("s") == "trial") "Trying: " else "Kept: ") + o.optString("r"), "Undo") {
                AlertDialog.Builder(this).setTitle("Drop this lesson?").setMessage(o.optString("r") + "\n\nWhy: " + o.optString("w").ifBlank { "—" })
                    .setPositiveButton("Drop it") { _, _ -> Mind.undoLesson(this, o.optLong("id")); render() }
                    .setNegativeButton("Keep", null).show()
            })
        }
        l.add(row("Her review of herself", "Open ›") {
            AlertDialog.Builder(this).setTitle("Athena on Athena")
                .setMessage(Prefs.selfReview(this).ifBlank { "The first one comes on Sunday evening." } + "\n\n" + Mind.slipsText(this))
                .setPositiveButton("OK", null).show()
        })
        cardOf(*l.toTypedArray())
    }

    private fun shareReport() {
        val text = Report.build(this)
        val clip = getSystemService(android.content.ClipboardManager::class.java)
        clip.setPrimaryClip(android.content.ClipData.newPlainText("WakeCall report", text))
        Prefs.setLastExport(this, System.currentTimeMillis())
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }, "Send report to Claude"))
    }

    private fun importUpdate() {
        val clip = getSystemService(android.content.ClipboardManager::class.java)
        val pasted = clip.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        val et = field(pasted, "Paste Claude's ${Report.MARK} block here",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply { minLines = 4; maxLines = 8 }
        AlertDialog.Builder(this).setTitle("Import update from Claude")
            .setView(dialogBox(et))
            .setPositiveButton("Check") { _, _ ->
                val parsed = Report.parse(et.text.toString())
                if (parsed == null) {
                    Toast.makeText(this, "No valid ${Report.MARK} block found.", Toast.LENGTH_LONG).show()
                } else {
                    AlertDialog.Builder(this).setTitle("Apply these changes?").setMessage(parsed.summary)
                        .setPositiveButton("Apply") { _, _ -> Report.apply(this, parsed); NotionSync.syncAsync(this); render() }
                        .setNegativeButton("Cancel", null).show()
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Quick quiz on what he's studying now: the current study block, else the next study item. */
    private fun sparNow() {
        if (Prefs.apiKey(this).isBlank()) { editApiKey(); return }
        if (Prefs.geminiKey(this).isBlank()) { Toast.makeText(this, "Sparring needs the Gemini key (Live call).", Toast.LENGTH_LONG).show(); return }
        val nowMin = java.util.Calendar.getInstance().let { it.get(java.util.Calendar.HOUR_OF_DAY) * 60 + it.get(java.util.Calendar.MINUTE) }
        val block = if (Watchdog.planFresh(this)) Watchdog.todayBlocks(this).firstOrNull { nowMin in it.first until it.second }?.third else null
        val topic = block ?: Study.nextText(this, 1).lines().firstOrNull { it.isNotBlank() }?.removePrefix("-")?.trim() ?: ""
        Prefs.setCurrentReason(this, Manager.SPAR + topic.take(80))
        Manager.prefetch(this, Scheduler.MODE_PLANNED)
        startActivity(Intent(this, LiveCallActivity::class.java).putExtra("mode", Scheduler.MODE_PLANNED))
    }

    private fun callNow() {
        if (Prefs.apiKey(this).isBlank()) { editApiKey(); return }
        if (Prefs.geminiKey(this).isNotBlank()) {
            Manager.prefetch(this, Scheduler.MODE_CALL)
            startActivity(Intent(this, LiveCallActivity::class.java).putExtra("mode", Scheduler.MODE_CALL))
        } else {
            startActivity(Intent(this, CallActivity::class.java).putExtra("mode", Scheduler.MODE_CALL))
        }
    }

    private fun nextWake(): Long? {
        if (!Prefs.wakeEnabled(this) || Calls.blocked(this, true)) return null
        val t = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, Prefs.wakeHour(this@MainActivity))
            set(java.util.Calendar.MINUTE, Prefs.wakeMin(this@MainActivity))
            set(java.util.Calendar.SECOND, 0)
            if (timeInMillis < System.currentTimeMillis()) add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return t.timeInMillis
    }

    private fun upcomingCalls(): List<Pair<Long, String>> {
        val l = mutableListOf<Pair<Long, String>>()
        nextWake()?.let { l.add(it to "Wake-up call") }
        val now = System.currentTimeMillis()
        l.addAll(Prefs.plannedCalls(this).filter { it.first > now && Calls.wanted(this, it.second) && !Calls.blocked(this, Logic.isWake(it.second)) }
            .map { it.first to it.second.ifBlank { "Check-in" } })
        return l.sortedBy { it.first }.take(6)
    }

    private fun nextCallLine(): String {
        val n = upcomingCalls().firstOrNull()
        val q = Prefs.quietUntil(this)
        val random = (if (Prefs.checkEnabled(this)) " · surprise check-ins on" else "") +
            (if (q > System.currentTimeMillis()) " · quiet until ${timeFmt.format(Date(q))}" else "")
        return if (n == null) "No calls planned$random" else "Next: ${timeFmt.format(Date(n.first))} — ${n.second}$random"
    }

    /** (index, label, done) */
    private fun allTasks(): List<Triple<Int, String, Boolean>> = try {
        val a = org.json.JSONArray(Prefs.tasks(this))
        (0 until a.length()).map { i ->
            val t = a.getJSONObject(i)
            Triple(i, t.optString("task") + (t.optString("due").takeIf { d -> d.isNotBlank() }?.let { d -> " · ${friendlyDue(d)}" } ?: ""),
                t.optString("status") == "done")
        }
    } catch (_: Exception) { emptyList() }

    /** "2026-12-10 12:30" → "Today 12:30" / "Tomorrow" / "Fri 11 Dec". */
    private fun friendlyDue(d: String): String = try {
        val hasTime = d.trim().length > 10
        val date = SimpleDateFormat(if (hasTime) "yyyy-MM-dd HH:mm" else "yyyy-MM-dd", Locale.US).parse(d.trim())!!
        val cal = java.util.Calendar.getInstance()
        fun dayKey(c: java.util.Calendar) = c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR)
        val today = dayKey(cal)
        val target = java.util.Calendar.getInstance().apply { time = date }
        val day = when (dayKey(target) - today) {
            0 -> "Today"; 1 -> "Tomorrow"; -1 -> "Yesterday"
            else -> SimpleDateFormat("EEE d MMM", Locale.US).format(date)
        }
        if (hasTime) "$day ${SimpleDateFormat("HH:mm", Locale.US).format(date)}" else day
    } catch (_: Exception) { d }

    private fun taskRow(label: String, done: Boolean, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(13), dp(16), dp(13))
        isClickable = true
        setOnClickListener { onClick() }
        addView(text(if (done) "✓" else "○", 20f, if (done) green else sub).apply { setPadding(0, 0, dp(14), 0) })
        addView(text(label, 16f, if (done) sub else fg).apply {
            if (done) paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun confirmTask(i: Int, label: String, markDone: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(if (markDone) "Mark as done?" else "Reopen this task?")
            .setMessage(label)
            .setPositiveButton(if (markDone) "Done ✓" else "Reopen") { _, _ -> setTaskDone(i, markDone) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun setTaskDone(i: Int, done: Boolean) {
        try {
            val a = org.json.JSONArray(Prefs.tasks(this))
            a.getJSONObject(i).put("status", if (done) "done" else "open")
            Prefs.setTasks(this, a.toString())
        } catch (_: Exception) { }
        render()
    }

    private fun editResp(index: Int) {
        val list = Prefs.respList(this)
        val et = field(if (index >= 0) list[index] else "", "e.g. MED321 project with Yasamin",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        val b = AlertDialog.Builder(this).setTitle(if (index >= 0) "Responsibility" else "Add responsibility")
            .setView(dialogBox(et))
            .setPositiveButton("Save") { _, _ ->
                val v = et.text.toString().trim()
                if (v.isNotBlank()) { if (index >= 0) list[index] = v else list.add(v); Prefs.setResp(this, list) }
                render()
            }
            .setNeutralButton("Cancel", null)
        if (index >= 0) b.setNegativeButton("Delete") { _, _ -> list.removeAt(index); Prefs.setResp(this, list); render() }
        b.show()
    }

    private fun confirmUndo(i: Int, label: String) {
        AlertDialog.Builder(this).setTitle("Undo this change?").setMessage(label)
            .setPositiveButton("Undo") { _, _ -> Manager.undo(this, i); render() }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------- settings ----------

    private fun renderSettings() {
        topBar("Settings", "✕") { settingsOpen = false; render() }
        content.addView(View(this), LinearLayout.LayoutParams(1, dp(8)))

        cardOf(
            section("Calls"),
            row("All calls", Calls.label(this)) { AssistActivity.stopCalls(this) { render() } },
            row("What can ring now", if (Calls.canRing(this).isEmpty()) "Nothing" else "${Calls.canRing(this).size} thing(s)") {
                AlertDialog.Builder(this).setTitle("What can ring now")
                    .setMessage(Calls.canRing(this).joinToString("\n") { "• $it" }.ifBlank { "Nothing. Texts still arrive." }).setPositiveButton("OK", null).show()
            }
        )

        cardOf(
            section("Without internet"),
            row("Wake-up lines in her voice", "${WakeLines.recorded(this)} of ${Logic.WAKE_LINES.size}") { recordLines() },
            row("Test the offline alarm", "In 10 s") {
                Scheduler.testIn(this, Scheduler.MODE_OFFLINE_TEST, 10)
                Toast.makeText(this, "Lock the phone. It will be loud.", Toast.LENGTH_LONG).show()
            },
            row("Offline brain (Gemma)", LocalBrain.state(this)) { gemma() }
        )

        cardOf(
            switchRow("Wake-up call", "Talks first until you're up, then plans your day", Prefs.wakeEnabled(this)) { on ->
                Prefs.setWakeEnabled(this, on); Scheduler.cancelSnooze(this); reschedule()
            },
            row("Time", "%02d:%02d".format(Prefs.wakeHour(this), Prefs.wakeMin(this))) {
                TimePickerDialog(this, { _, h, m -> Prefs.setWakeTime(this, h, m); reschedule() },
                    Prefs.wakeHour(this), Prefs.wakeMin(this), true).show()
            },
            switchRow("Morning guilt push", "Opens with what already went wrong and what staying in bed costs", Prefs.guiltOn(this)) { on -> Prefs.setGuiltOn(this, on) }
        )

        cardOf(
            switchRow("Check-ins from Athena", "A text first; she rings only if you ignore it for 10 min. Calls you asked for always ring", Prefs.plannedEnabled(this)) { on ->
                Prefs.setPlannedEnabled(this, on); reschedule()
            },
            switchRow("Random check-ins", "Extra texts at unpredictable times", Prefs.checkEnabled(this)) { on ->
                Prefs.setCheckEnabled(this, on); reschedule()
            },
            row("Allowed hours", "%02d:00–%02d:00 · ${Prefs.checksPerDay(this)} random/day".format(Prefs.checkStart(this), Prefs.checkEnd(this))) {
                editCheckWindow()
            }
        )

        val langName = languages.firstOrNull { it.first == Prefs.lang(this) }?.second ?: Prefs.lang(this)
        cardOf(
            row("Live call voice", Prefs.geminiVoice(this)) { chooseGeminiVoice() },
            row("Backup phone voice", prettyVoice(Prefs.voice(this))) { chooseVoice() },
            row("Language", langName) { chooseLanguage() },
            row("Tone", listOf("Soft", "Balanced", "Strict")[Prefs.tone(this)]) {
                AlertDialog.Builder(this).setTitle("How Athena talks to you")
                    .setSingleChoiceItems(arrayOf("Soft — relaxed, friendly", "Balanced — short, warm, on your side",
                        "Strict — firm, minimal words"), Prefs.tone(this)) { d, i -> Prefs.setTone(this, i); d.dismiss(); render() }
                    .show()
            },
            row("Personality", listOf("Secretary", "Athena (mentor)")[Prefs.persona(this)]) {
                AlertDialog.Builder(this).setTitle("Athena's personality")
                    .setSingleChoiceItems(arrayOf("Secretary — plain, practical",
                        "Athena — your mentor and ally: strategist, demanding about results, on your side, changes tactics instead of getting colder"),
                        Prefs.persona(this)) { d, i -> Prefs.setPersona(this, i); d.dismiss(); render() }
                    .show()
            },
            switchRow("Interrupt by talking", "Tapping the call screen always works", Prefs.voiceInterrupt(this)) { on ->
                Prefs.setVoiceInterrupt(this, on)
            }
        )

        cardOf(
            section("Watchdog — surprise calls"),
            if (!Watchdog.hasAccess(this)) row("Usage access", "Allow — needed") {
                tryStart(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } else row("Usage access", "On") {},
            switchRow("During work blocks", "Calls if you drift to Instagram, YouTube… in a study block", Prefs.watchOn(this)) { on ->
                Prefs.setWatchOn(this, on); reschedule() },
            switchRow("After lights-out", "Calls once a night if you're still on the phone", Prefs.nightWatchOn(this)) { on ->
                Prefs.setNightWatchOn(this, on); reschedule() },
            row("Lights-out", Prefs.lightsOut(this)) { pickTime(Prefs.lightsOut(this)) { Prefs.setLightsOut(this, it); reschedule() } },
            row("Today", Watchdog.todayText(this).lines().first().removePrefix("Screen today: ").take(34)) {
                AlertDialog.Builder(this).setTitle("Phone today").setMessage(Watchdog.todayText(this))
                    .setPositiveButton("Close", null).show()
            },
            row("Side-key assistant", "Set Athena") {
                Toast.makeText(this, "Pick Athena as Digital assistant app, then set Side key → Press and hold → Digital assistant. Holding it opens the quick sheet.", Toast.LENGTH_LONG).show()
                tryStart(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            }
        )

        cardOf(
            section("Secretary routine"),
            switchRow("Evening review", "A text first; skipped if you already did it with her", Prefs.reviewOn(this)) { on ->
                Prefs.setReviewOn(this, on); reschedule() },
            row("Review time", Prefs.reviewTime(this)) { pickTime(Prefs.reviewTime(this)) { Prefs.setReviewTime(this, it); reschedule() } },
            switchRow("Sunday week planning", "Plans next week with you", Prefs.weekPlanOn(this)) { on ->
                Prefs.setWeekPlanOn(this, on); reschedule() },
            row("Week planning time (Sun)", Prefs.weekPlanTime(this)) { pickTime(Prefs.weekPlanTime(this)) { Prefs.setWeekPlanTime(this, it); reschedule() } }
        )

        cardOf(
            section("Your time"),
            row("Timetable (dated)", "${Schedule.datedLines(this).size} entries") { editText("Timetable — one per line:\n2026-12-10 09:30-10:20 Hormone receptors", Prefs.scheduleText(this)) { Prefs.setScheduleText(this, it) } },
            row("Weekly blocks", "${Schedule.weeklyLines(this).size} blocks") { editText("Weekly — one per line:\nWed 20:00-21:30 Turkish class", Prefs.weeklyText(this)) { Prefs.setWeeklyText(this, it) } },
            switchRow("Read phone calendar", "Google Calendar etc. — read-only", Prefs.calendarOn(this)) { on ->
                Prefs.setCalendarOn(this, on)
                if (on && checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED)
                    requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), 2)
            },
            row("Absences", Report.absencesText(this).lines().first().take(34)) {
                AlertDialog.Builder(this).setTitle("Absences").setMessage(Report.absencesText(this))
                    .setPositiveButton("Close", null)
                    .setNegativeButton("Clear") { _, _ -> Prefs.setAbsences(this, org.json.JSONArray()); render() }.show()
            }
        )

        cardOf(
            section("Notion — connects the app to Claude chat"),
            row("Integration key", if (Prefs.notionKey(this).isBlank()) "Not set" else "••••" + Prefs.notionKey(this).takeLast(4)) {
                editText("Notion integration key (ntn_…)", Prefs.notionKey(this), password = true) { Prefs.setNotionKey(this, it); NotionSync.schedulePeriodic(this) } },
            row("Athena page link", if (Prefs.notionPage(this).isBlank()) "Not set" else "Set") {
                editText("Link of the Notion page shared with the integration", Prefs.notionPage(this)) { Prefs.setNotionPage(this, it); NotionSync.schedulePeriodic(this) } },
            row("Sync now", Prefs.notionStatus(this).take(30)) {
                Toast.makeText(this, "Syncing…", Toast.LENGTH_SHORT).show()
                val app = applicationContext
                Thread { val r = NotionSync.sync(app); runOnUiThread { Toast.makeText(this, "Notion: $r", Toast.LENGTH_LONG).show(); render() } }.start()
            }
        )

        cardOf(
            row("Claude API key", maskedKey()) { editApiKey() },
            row("Gemini key (live calls)", if (Prefs.geminiKey(this).isBlank()) "Not set" else "••••" + Prefs.geminiKey(this).takeLast(4)) { editGeminiKey() }
        )

        content.addView(text("Manager review after last call: ${Prefs.lastReview(this)}", 13f, sub).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(18), 0, 0)
        })

        content.addView(text("Test: wake-up call in 1 minute", 14f, sub).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(22), 0, dp(6))
            setOnClickListener {
                Scheduler.testIn(this@MainActivity, Scheduler.MODE_WAKE, 60)
                Toast.makeText(this@MainActivity, "Test call in ~1 min. Lock your phone.", Toast.LENGTH_LONG).show()
            }
        })
    }

    private fun recordLines() {
        if (WakeLines.recorded(this) == Logic.WAKE_LINES.size) { Toast.makeText(this, "All recorded. Tomorrow's own line is added every evening.", Toast.LENGTH_LONG).show(); return }
        if (Prefs.geminiKey(this).isBlank() || !Offline.online(this)) { Toast.makeText(this, "Needs internet and the Gemini key", Toast.LENGTH_LONG).show(); return }
        Toast.makeText(this, "Recording. This takes a minute or two…", Toast.LENGTH_LONG).show()
        val app = applicationContext
        Thread {
            val n = WakeLines.refresh(app, all = true)
            runOnUiThread {
                val have = WakeLines.recorded(app)
                Toast.makeText(app, if (have == Logic.WAKE_LINES.size) "All $have lines are recorded" else "Recorded $n now, $have in total. The free limit is used up for now; the rest follows by itself", Toast.LENGTH_LONG).show()
                if (!isDestroyed) render()
            }
        }.start()
    }

    private fun gemma() {
        val st = LocalBrain.state(this)
        when {
            LocalBrain.installed(this) -> AlertDialog.Builder(this).setTitle("Offline brain").setMessage("Gemma is ready. Athena uses it only when Claude can't be reached. It takes 2.6 GB.")
                .setPositiveButton("Test it") { _, _ -> testGemma() }.setNeutralButton("Delete") { _, _ -> LocalBrain.delete(this); render() }.setNegativeButton("Close", null).show()
            st.startsWith("Downloading") || st.startsWith("Waiting") || st.startsWith("Starting") ->
                AlertDialog.Builder(this).setTitle("Offline brain").setMessage(st).setPositiveButton("OK") { _, _ -> render() }
                    .setNeutralButton("Stop") { _, _ -> LocalBrain.delete(this); render() }.show()
            else -> AlertDialog.Builder(this).setTitle("Download Gemma?").setMessage("2.6 GB over Wi-Fi, once. It turns what you type into commands when there is no internet. The app can't use the copy from AI Edge Gallery.")
                .setPositiveButton("Download") { _, _ -> Toast.makeText(this, LocalBrain.download(this), Toast.LENGTH_LONG).show(); render() }.setNegativeButton("Cancel", null).show()
        }
    }

    private fun testGemma() {
        Toast.makeText(this, "Asking Gemma: \"am I free Thursday at 19:30\"…", Toast.LENGTH_LONG).show()
        val app = applicationContext
        Thread {
            val t0 = System.currentTimeMillis()
            val j = LocalBrain.command(app, "am I free Thursday at 19:30?")
            val s = (System.currentTimeMillis() - t0) / 1000.0
            val r = j?.let { Talk.run(app, it) }
            runOnUiThread { if (!isDestroyed) AlertDialog.Builder(this).setTitle(if (r == null) "Didn't work" else "Works")
                .setMessage("Gemma: ${j ?: "no answer"}\nAthena: ${r?.text ?: "–"}\n${if (LocalBrain.lastError.isBlank()) "" else "Reason: ${LocalBrain.lastError.take(300)}\n"}${"%.1f".format(Locale.US, s)} s (the first time includes loading)").setPositiveButton("OK", null).show() }
        }.start()
    }

    private fun pickTime(cur: String, onSet: (String) -> Unit) {
        val (h, m) = cur.split(":").map { it.toIntOrNull() ?: 0 }
        TimePickerDialog(this, { _, hh, mm -> onSet("%02d:%02d".format(hh, mm)) }, h, m, true).show()
    }

    private fun editText(title: String, value: String, password: Boolean = false, onSave: (String) -> Unit) {
        val et = field(value, "", if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply { if (!password) { minLines = 6; gravity = Gravity.TOP } }
        AlertDialog.Builder(this).setTitle(title).setView(dialogBox(et))
            .setPositiveButton("Save") { _, _ -> onSave(et.text.toString()); render() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showWeek() {
        AlertDialog.Builder(this).setTitle("Your time").setMessage(Schedule.context(this))
            .setPositiveButton("Close", null).show()
    }

    private fun prettyVoice(name: String): String {
        if (name.isBlank()) return "Best available"
        val parts = name.split("-")
        val lang = try { Locale.forLanguageTag(parts.take(2).joinToString("-")).displayName } catch (_: Exception) { "" }
        val online = if (name.contains("network")) " · online" else ""
        return (lang.ifBlank { "Voice" } + online)
    }

    private fun reschedule() {
        Scheduler.rescheduleAll(this)
        render()
    }

    // ---------- setup ----------

    private fun missingMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
    private fun missingNotif() = Build.VERSION.SDK_INT >= 33 &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    private fun missingFullScreen() = Build.VERSION.SDK_INT >= 34 &&
        !getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
    private fun missingBattery() = !getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    private fun needsSetup() = Prefs.apiKey(this).isBlank() || missingMic() || missingNotif() || missingFullScreen() || missingBattery()

    private fun setupCard() {
        val rows = mutableListOf<View>()
        rows.add(text("Finish setup", 16f, amber, bold = true).apply { setPadding(dp(16), dp(14), dp(16), dp(4)) })
        if (Prefs.apiKey(this).isBlank()) rows.add(row("Add API key", "Needed for calls") { editApiKey() })
        if (missingMic() || missingNotif()) rows.add(row("Microphone & notifications", "Allow") {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(perms.toTypedArray(), 1)
        })
        if (missingFullScreen()) rows.add(row("Full-screen calls", "Allow") {
            tryStart(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
        })
        if (missingBattery()) rows.add(row("Battery optimisation", "Turn off") {
            tryStart(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        })
        cardOf(*rows.toTypedArray())
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        render()
    }

    private fun tryStart(i: Intent) {
        try { startActivity(i) } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (_: Exception) { }
        }
    }

    // ---------- dialogs ----------

    private fun field(value: String, hint: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
        setText(value); this.hint = hint; inputType = type
    }

    private fun dialogBox(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(8), dp(22), 0)
        views.forEach { addView(it) }
    }

    private fun editApiKey() {
        val et = field(Prefs.apiKey(this), "sk-ant-api…", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        AlertDialog.Builder(this).setTitle("Anthropic API key").setView(dialogBox(et))
            .setPositiveButton("Save") { _, _ -> Prefs.setApiKey(this, et.text.toString()); render() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun editGeminiKey() {
        val et = field(Prefs.geminiKey(this), "Gemini API key (aistudio.google.com)",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        AlertDialog.Builder(this).setTitle("Gemini key")
            .setMessage("Enables live calls: fast, natural voice, real interrupting — with Claude directing behind the scenes. " +
                "Free key: aistudio.google.com → Get API key. Leave empty for classic Claude-only calls.")
            .setView(dialogBox(et))
            .setPositiveButton("Save") { _, _ -> Prefs.setGeminiKey(this, et.text.toString()); render() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun editCheckWindow() {
        val s = field(Prefs.checkStart(this).toString(), "From hour (0–23)", InputType.TYPE_CLASS_NUMBER)
        val e = field(Prefs.checkEnd(this).toString(), "Until hour (1–24)", InputType.TYPE_CLASS_NUMBER)
        val n = field(Prefs.checksPerDay(this).toString(), "Calls per day (1–8)", InputType.TYPE_CLASS_NUMBER)
        AlertDialog.Builder(this).setTitle("Check-in calls")
            .setView(dialogBox(label("From hour"), s, label("Until hour"), e, label("Calls per day"), n))
            .setPositiveButton("Save") { _, _ ->
                Prefs.setCheckWindow(this,
                    s.text.toString().toIntOrNull() ?: 10,
                    e.text.toString().toIntOrNull() ?: 22,
                    n.text.toString().toIntOrNull() ?: 2)
                reschedule()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun editContext() {
        val et = field(Prefs.context(this), "Your responsibilities, one per line",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply { minLines = 6; gravity = Gravity.TOP }
        AlertDialog.Builder(this).setTitle("What Athena knows about you").setView(dialogBox(et))
            .setPositiveButton("Save") { _, _ -> Prefs.setContext(this, et.text.toString()); render() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun tasksSummary(): String {
        val open = Manager.tasksText(this).lines().count { it.startsWith("•") }
        return if (open == 0) "None yet" else "$open open"
    }

    private fun showTasks() {
        AlertDialog.Builder(this).setTitle("Tasks Athena is tracking")
            .setMessage(Manager.tasksText(this).ifBlank { "Nothing yet. After each call, Athena updates this list from what you said." })
            .setPositiveButton("Close", null)
            .setNegativeButton("Clear all") { _, _ -> Prefs.setTasks(this, "[]"); render() }
            .show()
    }

    private fun notesSummary(): String {
        val n = Prefs.notes(this).lines().count { it.isNotBlank() }
        return if (n == 0) "None yet" else "$n saved"
    }

    private fun showNotes() {
        AlertDialog.Builder(this).setTitle("Notes from calls")
            .setMessage("WHAT ATHENA KNOWS ABOUT YOU\n" + Prefs.profile(this).ifBlank { "(not written yet — after a few calls)" } +
                "\n\nNOTES\n" + Prefs.notes(this).ifBlank { "Nothing yet. Athena saves one line after each call." })
            .setPositiveButton("Close", null)
            .setNeutralButton("Reset profile") { _, _ -> Prefs.clearProfile(this); render() }
            .setNegativeButton("Clear notes") { _, _ -> Prefs.clearNotes(this); render() }
            .show()
    }

    private var previewPlayer: PcmPlayer? = null

    private fun chooseGeminiVoice() {
        val voices = GeminiTts.VOICES
        AlertDialog.Builder(this).setTitle("Gemini voice (tap to hear — uses 1 of today's free lines)")
            .setItems(voices.map { v -> (if (v == Prefs.geminiVoice(this)) "✓ " else "") + "$v — ${GeminiTts.TRAITS[v]}" }.toTypedArray()) { _, i ->
                Prefs.setGeminiVoice(this, voices[i])
                render()
                if (Prefs.geminiKey(this).isBlank()) { editGeminiKey(); return@setItems }
                Toast.makeText(this, "Generating sample…", Toast.LENGTH_SHORT).show()
                val app = applicationContext
                Thread {
                    val a = GeminiTts.synthesize(app, "Alef. It's Athena. One move at a time — what's yours right now?",
                        GeminiTts.style(Scheduler.MODE_CALL))
                    runOnUiThread {
                        if (a == null) Toast.makeText(this, "Couldn't get a sample (free limit used up or no connection).", Toast.LENGTH_LONG).show()
                        else (previewPlayer ?: PcmPlayer().also { previewPlayer = it }).play(a, {}, {})
                    }
                }.start()
            }
            .setNegativeButton("Close", null).show()
    }

    private fun chooseLanguage() {
        AlertDialog.Builder(this).setTitle("Language")
            .setItems(languages.map { it.second }.toTypedArray()) { _, i ->
                Prefs.setLang(this, languages[i].first); render()
            }.show()
    }

    private fun chooseVoice() {
        previewTts?.shutdown()
        previewTts = TextToSpeech(this) { st ->
            val t = previewTts
            runOnUiThread {
                if (st != TextToSpeech.SUCCESS || t == null) {
                    Toast.makeText(this, "Text-to-speech not available", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val voices = Voices.candidates(this, t)
                if (voices.isEmpty()) {
                    Toast.makeText(this, "No voices for this language. Install 'Speech Services by Google'.", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                AlertDialog.Builder(this).setTitle("Tap a voice to hear it")
                    .setItems(voices.map { Voices.label(it) }.toTypedArray()) { _, i ->
                        val v = voices[i]
                        Prefs.setVoice(this, v.name)
                        t.voice = v
                        t.setSpeechRate(Voices.RATE)
                        t.speak("Alef. Wake up. This is how I'll sound on your calls.", TextToSpeech.QUEUE_FLUSH, null, "preview")
                        render()
                    }
                    .setNegativeButton("Close", null).show()
            }
        }
    }

    private fun maskedKey(): String {
        val k = Prefs.apiKey(this)
        return if (k.isBlank()) "Not set" else "••••" + k.takeLast(4)
    }

    // ---------- building blocks ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat()
    }

    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun label(t: String) = text(t, 13f, sub).apply { setPadding(0, dp(10), 0, 0) }

    private fun cardOf(vararg rows: View) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 22)
        }
        rows.forEachIndexed { i, r ->
            if (i > 0 && r !is TextView && !(i == 1 && rows[0].tag == "section")) box.addView(View(this).apply { setBackgroundColor(line) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply { setMargins(dp(16), 0, dp(16), 0) })
            box.addView(r)
        }
        content.addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })
    }

    private fun row(title: String, value: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        isClickable = true
        setOnClickListener { onClick() }
        addView(text(title, 16f, fg), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (value.isNotBlank()) addView(text(value, 14f, sub).apply {
            gravity = Gravity.END
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = (resources.displayMetrics.widthPixels * 0.42).toInt()
            setPadding(dp(12), 0, 0, 0)
        })
    }

    private fun section(title: String, action: String? = null, onAction: (() -> Unit)? = null) = LinearLayout(this).apply {
        tag = "section"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(2))
        addView(text(title.uppercase(), 12f, sub, bold = true).apply { letterSpacing = 0.08f },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (action != null) addView(text(action, 14f, accent, bold = true).apply {
            setPadding(dp(12), dp(4), 0, dp(4)); setOnClickListener { onAction?.invoke() }
        })
    }

    private fun note(t: String) = text(t, 15f, fg).apply {
        setPadding(dp(16), dp(8), dp(16), dp(14))
        setLineSpacing(0f, 1.15f)
    }

    private fun switchRow(title: String, subtitle: String, on: Boolean, onChange: (Boolean) -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(12), dp(14))
            val texts = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(title, 16f, fg, bold = true))
                addView(text(subtitle, 13f, sub))
            }
            addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(Switch(this@MainActivity).apply {
                val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                thumbTintList = android.content.res.ColorStateList(states, intArrayOf(accent, Color.parseColor("#C9CDD3")))
                trackTintList = android.content.res.ColorStateList(states, intArrayOf(Color.parseColor("#5A4FA8"), Color.parseColor("#3A3F47")))
                isChecked = on
                setOnCheckedChangeListener { _, v -> onChange(v) }
            })
        }
}
