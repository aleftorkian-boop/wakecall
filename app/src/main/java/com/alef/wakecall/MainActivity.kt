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

    private val bg = Color.parseColor("#0E1013")
    private val card = Color.parseColor("#181B20")
    private val line = Color.parseColor("#262A31")
    private val fg = Color.parseColor("#F1F3F4")
    private val sub = Color.parseColor("#9AA0A6")
    private val green = Color.parseColor("#2E9D5B")
    private val amber = Color.parseColor("#F2B84B")

    private lateinit var content: LinearLayout
    private var previewTts: TextToSpeech? = null

    private val languages = listOf("en-US" to "English", "tr-TR" to "Türkçe", "fa-IR" to "فارسی")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(28), dp(18), dp(40))
        }
        setContentView(ScrollView(this).apply { setBackgroundColor(bg); addView(content) })
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onDestroy() {
        previewTts?.shutdown()
        super.onDestroy()
    }

    // ---------- screen ----------

    private fun render() {
        content.removeAllViews()

        content.addView(text("WakeCall", 30f, fg, bold = true))
        content.addView(text(statusLine(), 14f, sub).apply { setPadding(0, dp(4), 0, dp(22)) })

        content.addView(TextView(this).apply {
            text = "📞   Call Claude"
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = rounded(green, 32)
            setOnClickListener {
                if (Prefs.apiKey(this@MainActivity).isBlank()) { editApiKey(); return@setOnClickListener }
                if (Prefs.geminiKey(this@MainActivity).isNotBlank()) {
                    Manager.prefetch(this@MainActivity, Scheduler.MODE_CALL)
                    startActivity(Intent(this@MainActivity, LiveCallActivity::class.java).putExtra("mode", Scheduler.MODE_CALL))
                } else {
                    startActivity(Intent(this@MainActivity, CallActivity::class.java).putExtra("mode", Scheduler.MODE_CALL))
                }
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(64)))

        if (needsSetup()) setupCard()

        // Wake-up
        cardOf(
            switchRow("Wake-up call", "Claude talks first until you're up", Prefs.wakeEnabled(this)) { on ->
                Prefs.setWakeEnabled(this, on); Scheduler.cancelSnooze(this); reschedule()
            },
            row("Time", "%02d:%02d".format(Prefs.wakeHour(this), Prefs.wakeMin(this))) {
                TimePickerDialog(this, { _, h, m ->
                    Prefs.setWakeTime(this, h, m); reschedule()
                }, Prefs.wakeHour(this), Prefs.wakeMin(this), true).show()
            }
        )

        // Check-ins
        cardOf(
            switchRow("Random check-ins", "Surprise calls about your responsibilities", Prefs.checkEnabled(this)) { on ->
                Prefs.setCheckEnabled(this, on); reschedule()
            },
            row("When", "${Prefs.checksPerDay(this)}× a day, %02d:00–%02d:00".format(Prefs.checkStart(this), Prefs.checkEnd(this))) {
                editCheckWindow()
            }
        )

        // Voice
        val langName = languages.firstOrNull { it.first == Prefs.lang(this) }?.second ?: Prefs.lang(this)
        cardOf(
            row("Live call voice", Prefs.geminiVoice(this)) { chooseGeminiVoice() },
            row("Phone voice (backup)", Prefs.voice(this).ifBlank { "Best available" }.take(24)) { chooseVoice() },
            row("Language", langName) { chooseLanguage() },
            switchRow("Interrupt by talking", "Tapping the call screen always works", Prefs.voiceInterrupt(this)) { on ->
                Prefs.setVoiceInterrupt(this, on)
            }
        )

        // About you
        cardOf(
            row("What Claude knows about you", Prefs.context(this).lines().firstOrNull()?.take(40) + "…") { editContext() },
            row("Tasks Claude is tracking", tasksSummary()) { showTasks() },
            row("Notes from calls", notesSummary()) { showNotes() },
            row("API key", maskedKey()) { editApiKey() },
            row("Gemini key (live calls)", if (Prefs.geminiKey(this).isBlank()) "Not set" else "••••" + Prefs.geminiKey(this).takeLast(4)) { editGeminiKey() }
        )

        content.addView(text("Test: wake-up call in 1 minute", 14f, sub).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(22), 0, dp(6))
            setOnClickListener {
                Scheduler.testIn(this@MainActivity, Scheduler.MODE_WAKE, 60)
                Toast.makeText(this@MainActivity, "Test call in ~1 min. Lock your phone.", Toast.LENGTH_LONG).show()
            }
        })
    }

    private fun statusLine(): String {
        val f = SimpleDateFormat("EEE HH:mm", Locale.US)
        val parts = mutableListOf<String>()
        if (Prefs.wakeEnabled(this)) {
            val t = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, Prefs.wakeHour(this@MainActivity))
                set(java.util.Calendar.MINUTE, Prefs.wakeMin(this@MainActivity))
                if (timeInMillis < System.currentTimeMillis()) add(java.util.Calendar.DAY_OF_YEAR, 1)
            }
            parts.add("Wake-up ${f.format(Date(t.timeInMillis))}")
        }
        if (Prefs.checkEnabled(this)) parts.add("check-ins on")
        return if (parts.isEmpty()) "No calls scheduled" else parts.joinToString(" · ")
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
        AlertDialog.Builder(this).setTitle("What Claude knows about you").setView(dialogBox(et))
            .setPositiveButton("Save") { _, _ -> Prefs.setContext(this, et.text.toString()); render() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun tasksSummary(): String {
        val open = Manager.tasksText(this).lines().count { it.startsWith("•") }
        return if (open == 0) "None yet" else "$open open"
    }

    private fun showTasks() {
        AlertDialog.Builder(this).setTitle("Tasks Claude is tracking")
            .setMessage(Manager.tasksText(this).ifBlank { "Nothing yet. After each call, Claude updates this list from what you said." })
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
            .setMessage(Prefs.notes(this).ifBlank { "Nothing yet. Claude saves one line after each call." })
            .setPositiveButton("Close", null)
            .setNegativeButton("Clear all") { _, _ -> Prefs.clearNotes(this); render() }
            .show()
    }

    private var previewPlayer: PcmPlayer? = null

    private fun chooseGeminiVoice() {
        val voices = GeminiTts.VOICES
        AlertDialog.Builder(this).setTitle("Gemini voice (tap to hear — uses 1 of today's free lines)")
            .setItems(voices.toTypedArray()) { _, i ->
                Prefs.setGeminiVoice(this, voices[i])
                render()
                if (Prefs.geminiKey(this).isBlank()) { editGeminiKey(); return@setItems }
                Toast.makeText(this, "Generating sample…", Toast.LENGTH_SHORT).show()
                val app = applicationContext
                Thread {
                    val a = GeminiTts.synthesize(app, "Alef. Wake up. This is how I'll sound on your calls.",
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
            background = rounded(card, 20)
        }
        rows.forEachIndexed { i, r ->
            if (i > 0 && r !is TextView) box.addView(View(this).apply { setBackgroundColor(line) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply { setMargins(dp(16), 0, dp(16), 0) })
            box.addView(r)
        }
        content.addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })
    }

    private fun row(title: String, value: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(15), dp(16), dp(15))
        isClickable = true
        setOnClickListener { onClick() }
        addView(text(title, 16f, fg), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(text("$value  ›", 14f, sub).apply { gravity = Gravity.END; maxLines = 1 })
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
                isChecked = on
                setOnCheckedChangeListener { _, v -> onChange(v) }
            })
        }
}
