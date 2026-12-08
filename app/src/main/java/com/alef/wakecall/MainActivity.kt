package com.alef.wakecall

import android.Manifest
import android.app.Activity
import android.app.TimePickerDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.widget.Button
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

    private lateinit var keyEt: EditText
    private lateinit var wakeSw: Switch
    private lateinit var wakeBtn: Button
    private lateinit var checkSw: Switch
    private lateinit var startEt: EditText
    private lateinit var endEt: EditText
    private lateinit var perDayEt: EditText
    private lateinit var langEt: EditText
    private lateinit var ctxEt: EditText
    private lateinit var notesTv: TextView
    private var wakeH = 7
    private var wakeM = 30

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 80) }

        col.addView(Button(this).apply {
            text = "📞  Call Claude"; textSize = 22f
            setBackgroundColor(Color.parseColor("#2E7D32")); setTextColor(Color.WHITE)
            setOnClickListener {
                saveAll(false)
                startActivity(Intent(this@MainActivity, CallActivity::class.java).putExtra("mode", Scheduler.MODE_CALL))
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 200))

        header(col, "Anthropic API key")
        keyEt = EditText(this).apply {
            hint = "sk-ant-…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.apiKey(this@MainActivity))
        }
        col.addView(keyEt)

        header(col, "Wake-up call (Claude talks first)")
        wakeH = Prefs.wakeHour(this); wakeM = Prefs.wakeMin(this)
        wakeSw = Switch(this).apply { text = "Enabled"; isChecked = Prefs.wakeEnabled(this@MainActivity) }
        col.addView(wakeSw)
        wakeBtn = Button(this).apply {
            text = timeLabel()
            setOnClickListener {
                TimePickerDialog(this@MainActivity, { _, h, m -> wakeH = h; wakeM = m; text = timeLabel() },
                    wakeH, wakeM, true).show()
            }
        }
        col.addView(wakeBtn)

        header(col, "Random check-in calls")
        checkSw = Switch(this).apply { text = "Enabled"; isChecked = Prefs.checkEnabled(this@MainActivity) }
        col.addView(checkSw)
        startEt = numberField(col, "Earliest hour (0–23)", Prefs.checkStart(this))
        endEt = numberField(col, "Latest hour (1–24)", Prefs.checkEnd(this))
        perDayEt = numberField(col, "Calls per day (1–8)", Prefs.checksPerDay(this))

        header(col, "Language (en-US, tr-TR, fa-IR)")
        langEt = EditText(this).apply { setText(Prefs.lang(this@MainActivity)) }
        col.addView(langEt)

        col.addView(Button(this).apply {
            text = "🔊 Choose voice (with preview)"
            setOnClickListener { saveAll(false); chooseVoice() }
        })

        col.addView(Switch(this).apply {
            text = "Interrupt Claude by talking (experimental — tapping the screen always works)"
            isChecked = Prefs.voiceInterrupt(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setVoiceInterrupt(this@MainActivity, on) }
        })

        header(col, "Your responsibilities (Claude reads this every call)")
        ctxEt = EditText(this).apply {
            setText(Prefs.context(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
        }
        col.addView(ctxEt)

        col.addView(Button(this).apply {
            text = "Save & schedule"
            setOnClickListener { saveAll(true) }
        })

        header(col, "Setup (do once)")
        col.addView(Button(this).apply {
            text = "1. Grant microphone + notifications"
            setOnClickListener {
                val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
                requestPermissions(perms.toTypedArray(), 1)
            }
        })
        col.addView(Button(this).apply {
            text = "2. Allow full-screen calls"
            setOnClickListener {
                val i = if (Build.VERSION.SDK_INT >= 34)
                    Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))
                else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                tryStart(i)
            }
        })
        col.addView(Button(this).apply {
            text = "3. Don't let battery saver kill it"
            setOnClickListener {
                val pm = getSystemService(PowerManager::class.java)
                if (pm.isIgnoringBatteryOptimizations(packageName)) {
                    Toast.makeText(this@MainActivity, "Already allowed", Toast.LENGTH_SHORT).show()
                } else {
                    tryStart(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                }
            }
        })
        col.addView(Button(this).apply {
            text = "Test: wake-up call in 1 minute"
            setOnClickListener {
                saveAll(false)
                Scheduler.testIn(this@MainActivity, Scheduler.MODE_WAKE, 60)
                Toast.makeText(this@MainActivity, "Lock your phone. Ringing in ~1 min.", Toast.LENGTH_LONG).show()
            }
        })

        header(col, "What Claude remembers from calls")
        notesTv = TextView(this).apply { textSize = 14f }
        col.addView(notesTv)
        col.addView(Button(this).apply {
            text = "Clear call notes"
            setOnClickListener { Prefs.clearNotes(this@MainActivity); refreshNotes() }
        })

        setContentView(ScrollView(this).apply { addView(col) })
        refreshNotes()
    }

    private var previewTts: android.speech.tts.TextToSpeech? = null

    private fun chooseVoice() {
        previewTts?.shutdown()
        previewTts = android.speech.tts.TextToSpeech(this) { st ->
            val t = previewTts
            if (st != android.speech.tts.TextToSpeech.SUCCESS || t == null) {
                runOnUiThread { Toast.makeText(this, "Text-to-speech not available", Toast.LENGTH_LONG).show() }
            } else {
                val voices = Voices.candidates(this, t)
                runOnUiThread {
                    if (voices.isEmpty()) {
                        Toast.makeText(this,
                            "No voices for this language. Install 'Speech Services by Google' from the Play Store.",
                            Toast.LENGTH_LONG).show()
                    } else {
                        val labels = voices.map { Voices.label(it) }.toTypedArray()
                        android.app.AlertDialog.Builder(this)
                            .setTitle("Pick a voice (it will play a sample)")
                            .setItems(labels) { _, i ->
                                val v = voices[i]
                                Prefs.setVoice(this, v.name)
                                t.voice = v
                                t.setSpeechRate(Voices.RATE)
                                t.speak("Alef. Wake up. This is how I'll sound on your calls.",
                                    android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "preview")
                                Toast.makeText(this, "Saved: ${Voices.label(v)}", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton("Close", null)
                            .show()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        previewTts?.shutdown()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (::notesTv.isInitialized) refreshNotes()
    }

    private fun refreshNotes() {
        notesTv.text = Prefs.notes(this).ifBlank { "(nothing yet)" }
    }

    private fun timeLabel() = "Wake at %02d:%02d".format(wakeH, wakeM)

    private fun header(col: LinearLayout, t: String) {
        col.addView(TextView(this).apply {
            text = t; textSize = 17f; setPadding(0, 36, 0, 8)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
    }

    private fun numberField(col: LinearLayout, label: String, v: Int): EditText {
        col.addView(TextView(this).apply { text = label })
        val et = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(v.toString()) }
        col.addView(et)
        return et
    }

    private fun tryStart(i: Intent) {
        try { startActivity(i) } catch (_: Exception) {
            tryStartFallback()
        }
    }

    private fun tryStartFallback() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (_: Exception) { }
    }

    private fun saveAll(showResult: Boolean) {
        val s = startEt.text.toString().toIntOrNull() ?: 10
        val e = endEt.text.toString().toIntOrNull() ?: 22
        Prefs.save(
            this, keyEt.text.toString(), wakeSw.isChecked, wakeH, wakeM,
            checkSw.isChecked, s.coerceIn(0, 23), e.coerceIn(1, 24),
            (perDayEt.text.toString().toIntOrNull() ?: 2).coerceIn(1, 8),
            langEt.text.toString(), ctxEt.text.toString()
        )
        val wake = Scheduler.scheduleWake(this)
        val check = Scheduler.scheduleNextCheck(this)
        if (showResult) {
            val f = SimpleDateFormat("EEE HH:mm", Locale.US)
            val msg = buildString {
                append("Saved.")
                if (wake != null) append("\nWake-up: ${f.format(Date(wake))}")
                if (check != null) append("\nNext check-in: a surprise 😉")
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }
}
