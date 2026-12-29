package com.alef.wakecall

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Face to face: Athena looks at him, asks about one card, and the card changes while he answers.
 * No call, no ringing. Speaking and tapping do the same thing; without internet only tapping is left.
 */
class ReviewActivity : Activity() {

    private enum class Voice { CONNECTING, LIVE, TAP }

    private lateinit var flow: ReviewFlow
    private val undo = mutableListOf<Pair<String, String>>()
    private val main = Handler(Looper.getMainLooper())
    private var voice = Voice.TAP
    private var live: LiveSession? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val said = StringBuilder(); private val heard = StringBuilder()
    private val transcript = StringBuilder()
    private val sinceCard = StringBuilder() // his words since this card came up
    private var asked = false; private var cardAt = System.currentTimeMillis()
    private fun newCard() { sinceCard.clear(); asked = false; cardAt = System.currentTimeMillis() }
    private var newTurn = true
    private var spoke = false          // he said something out loud
    private var saved = false
    private var flash = 0L             // the finished card stays visible for a moment
    private var note = ""
    private lateinit var silence: Logic.Silence

    private lateinit var progress: TextView; private lateinit var soundBtn: TextView
    private lateinit var owl: OwlView; private lateinit var state: TextView; private lateinit var caption: TextView
    private lateinit var card: LinearLayout; private lateinit var buttons: LinearLayout; private lateinit var hint: TextView; private lateinit var undoBtn: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        flow = Review.flow(this)
        silence = Logic.Silence(false, 25_000L)
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        buildUi()
        Nudge.answered(this)
        // "Text" on the ringing screen means: not out loud.
        startVoice(Prefs.reviewVoice(this) && !intent.getBooleanExtra("quiet", false))
        render()
    }

    // ---------- screen ----------

    private fun dp(v: Int) = Ui.dp(this, v)
    private fun lp(h: Int = LinearLayout.LayoutParams.WRAP_CONTENT, top: Int = 0) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h).apply { topMargin = dp(top) }

    private fun buildUi() {
        val p = Ui.sheet(this, 0.92f)
        p.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(Ui.text(context, "Close", 15f, Ui.LILAC).apply { minHeight = dp(44); gravity = Gravity.CENTER_VERTICAL; setOnClickListener { finish() } }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            progress = Ui.text(context, "", 15f, Ui.SAND); addView(progress)
            soundBtn = Ui.text(context, "", 15f, Ui.LILAC).apply { minHeight = dp(44); gravity = Gravity.CENTER_VERTICAL or Gravity.END; setOnClickListener { toggleVoice() } }
            addView(soundBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        })
        owl = OwlView(this)
        p.addView(owl, LinearLayout.LayoutParams(dp(210), 0, 1f).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(4) })
        state = Ui.text(this, "", 15f, Ui.GOLD).apply { gravity = Gravity.CENTER; minLines = 1; maxLines = 2 }
        p.addView(state, lp(top = 6))
        caption = Ui.text(this, "", 21f, Ui.FG).apply { gravity = Gravity.CENTER; minLines = 2; maxLines = 4 }
        p.addView(caption, lp(top = 8))
        card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(14), dp(18), dp(14)); minimumHeight = dp(84); gravity = Gravity.CENTER_VERTICAL }
        p.addView(card, lp(top = 14))
        hint = Ui.text(this, "", 14f, Ui.SUB).apply { gravity = Gravity.CENTER }
        p.addView(hint, lp(top = 14))
        buttons = LinearLayout(this)
        p.addView(buttons, lp(top = 8))
        undoBtn = Ui.text(this, "Undo last", 15f, Ui.SUB).apply { gravity = Gravity.CENTER; minHeight = dp(44); setOnClickListener { goBack() } }
        p.addView(undoBtn, lp(top = 2))
    }

    private fun render() {
        val c = flow.card
        progress.text = if (flow.finished) "All done" else "${flow.i + 1} of ${flow.cards.size}"
        soundBtn.text = if (voice == Voice.TAP) "Voice off" else "Voice on"
        card.removeAllViews(); buttons.removeAllViews()
        val shown = if (System.currentTimeMillis() < flash) flow.log.lastOrNull() else null
        card.background = Ui.rounded(this, if (shown != null) Color.parseColor("#2A2550") else Ui.BG, 20)
        when {
            shown != null -> {
                card.addView(Ui.text(this, mark(shown), 14f, Ui.GOLD))
                card.addView(Ui.text(this, shown.card.label, 18f, Ui.FG))
            }
            c != null -> {
                if (c.whenText.isNotBlank()) card.addView(Ui.text(this, c.whenText.replaceFirstChar { it.uppercase() } + (if (c.moves > 0) " · moved ${c.moves}×" else ""), 14f, Ui.LILAC))
                card.addView(Ui.text(this, if (c.kind == ReviewFlow.Kind.ASK) "One question from me" else c.label, 18f, Ui.FG))
            }
            else -> card.addView(Ui.text(this, flow.summary() + (if (note.isNotBlank()) "\n$note" else ""), 16f, Ui.FG))
        }
        if (voice != Voice.LIVE) caption.text = if (flow.finished) closing() else flow.question()
        hint.text = when { flow.finished -> ""; voice == Voice.LIVE -> "Just answer out loud, or tap"; voice == Voice.CONNECTING -> "She's coming. You can already tap"; else -> "Tap your answer" }
        if (flow.finished) buttons.addView(Ui.pill(this, "Close", Ui.GOLD, Ui.BG) { finish() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(58)))
        else flow.options().forEachIndexed { i, o ->
            buttons.addView(Ui.pill(this, o.label, Ui.DEEP, Ui.FG, 16f) { tapped(o.key) }, LinearLayout.LayoutParams(0, dp(58), 1f).apply { if (i > 0) leftMargin = dp(8) })
        }
        face()
    }

    private fun mark(o: ReviewFlow.Outcome) = when (o.what) {
        "done" -> "Done"; "moved" -> "Moved to " + niceDue(o.due); "dropped" -> "Dropped"; "kept" -> "Still good"; "answered" -> "Noted"; else -> "Skipped" }

    private fun niceDue(d: String) = when (d.take(10)) { Answers.day(0) -> "today"; Answers.day(1) -> "tomorrow"; else -> d.take(10) } + d.drop(10)

    private fun closing() = if (flow.cards.isEmpty()) "Nothing to go over. Enjoy it, it's rare." else "That's everything. " + Answers.forDay(this, 1)

    private fun face() {
        val speaking = live?.isSpeaking() == true || tts?.isSpeaking == true
        owl.mood = when { System.currentTimeMillis() < flash -> OwlView.Mood.CARD; speaking -> OwlView.Mood.SPEAKING; else -> OwlView.Mood.LISTENING }
        state.text = when {
            flow.finished && !speaking -> ""
            voice == Voice.CONNECTING -> "Connecting…"
            voice == Voice.LIVE && speaking -> "Athena"
            voice == Voice.LIVE && heard.isNotBlank() -> "You: ${heard.toString().trim().takeLast(90)}"
            voice == Voice.LIVE -> "Listening"
            else -> note
        }
    }

    // ---------- answers: tap and voice end up in the same place ----------

    private fun tapped(key: String) {
        if (key == "type") { typeAnswer(); return }
        val s = take(key)
        if (s.error.isNotBlank()) { note = s.error; render(); return }
        live?.cutIn("[He tapped the screen: ${s.outcome?.let { mark(it) } ?: key.replace('_', ' ')}. Don't comment on it. ${flow.brief()}]")
        newTurn = true
        if (voice == Voice.TAP) sayByPhone()
    }

    private fun typeAnswer() {
        val et = EditText(this).apply { hint = flow.card?.label; setTextColor(Ui.FG); setHintTextColor(Ui.SUB) }
        AlertDialog.Builder(this, R.style.AthenaDialog).setTitle(flow.card?.label).setView(et)
            .setPositiveButton("Save") { _, _ -> val s = take("answer", note = et.text.toString()); if (s.error.isBlank()) live?.cutIn("[He typed his answer. ${flow.brief()}]") }
            .setNegativeButton("Cancel", null).show()
    }

    private fun take(key: String, time: String = "", note: String = ""): ReviewFlow.Step {
        silence.reply(System.currentTimeMillis())
        val s = flow.answer(key, time, note)
        s.outcome?.let { o ->
            undo.add(Review.apply(this, o))
            this.note = ""
            flash = System.currentTimeMillis() + 900
            main.postDelayed({ if (!isDestroyed) render() }, 920)
        }
        heard.clear(); newCard()
        if (flow.finished) done()
        render()
        return s
    }

    private fun goBack() {
        if (stored) return
        val whole = flow.stage == ReviewFlow.Stage.FIRST
        val o = flow.back()
        if (whole && o == null) return
        if (o != null && undo.isNotEmpty()) Review.undo(this, undo.removeAt(undo.size - 1))
        flash = 0; saved = false; note = ""; newCard()
        render()
        live?.cutIn("[He went one card back on the screen. ${flow.brief()}]")
    }

    // ---------- voice ----------

    private fun toggleVoice() {
        val on = voice == Voice.TAP
        Prefs.setReviewVoice(this, on)
        note = ""
        if (on) startVoice(true) else { stopVoice(); voice = Voice.TAP }
        render()
    }

    private fun startVoice(on: Boolean) {
        if (!on || flow.finished) { voice = Voice.TAP; return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED || Prefs.geminiKey(this).isBlank() || !Offline.online(this)) {
            tapMode(if (Offline.online(this)) "No microphone or Gemini key, so tap your answers" else "No internet: tap your answers"); return
        }
        voice = Voice.CONNECTING
        AudioRoute.enterCall(this)
        live = LiveSession(applicationContext, instructions(), tools(), callbacks).also { it.start("[He just opened the review and is looking at you. ${flow.brief()}]") }
        main.removeCallbacks(ticker); main.post(ticker)
    }

    /** Voice isn't possible: the phone's own voice reads the questions and he taps. */
    private fun tapMode(why: String) {
        live = null; voice = Voice.TAP; note = why
        AudioRoute.leaveCall(this)
        volumeControlStream = AudioManager.STREAM_MUSIC
        if (tts == null) tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) { ttsReady = true; try { tts?.language = Locale.forLanguageTag(Prefs.lang(this)); tts?.let { Voices.apply(this, it) } } catch (_: Exception) { }; sayByPhone() }
        }
        main.removeCallbacks(ticker); main.post(ticker)
        render()
    }

    private fun sayByPhone() {
        if (!ttsReady || voice != Voice.TAP) return
        val c = flow.card
        tts?.speak(if (c == null) closing() else if (flow.stage == ReviewFlow.Stage.FIRST && c.kind != ReviewFlow.Kind.ASK) "${c.label}. ${flow.question()}" else flow.question(), TextToSpeech.QUEUE_FLUSH, null, "r")
    }

    private fun stopVoice() {
        live?.close(); live = null
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) { }
        tts = null; ttsReady = false
        AudioRoute.leaveCall(this)
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (isDestroyed) return
            face()
            val s = live
            if (voice == Voice.LIVE && s != null) {
                val now = System.currentTimeMillis()
                if (s.isSpeaking() || flow.finished) silence.sound(now)
                else when (silence.tick(now)) {
                    Logic.Step.ASK -> s.cutIn("[He has been quiet for a while. Ask the same thing once more, shorter.]")
                    Logic.Step.GIVE_UP -> { s.close(); tapMode("I stopped listening. Tap, or turn my voice on again") }
                    else -> {}
                }
            }
            main.postDelayed(this, 120)
        }
    }

    private val callbacks = object : LiveSession.Callbacks {
        override fun onReady() { voice = Voice.LIVE; silence.start(System.currentTimeMillis()); render() }
        override fun onSaid(piece: String) {
            if (newTurn) { said.clear(); newTurn = false; heard.clear() }
            asked = true
            said.append(piece); caption.text = said.toString().trim()
        }
        override fun onHeard(piece: String) { spoke = true; heard.append(piece)
            // The tail of his last answer can still be arriving: it belongs to the old card until she has asked the new one.
            if (asked || System.currentTimeMillis() - cardAt > 4_000) sinceCard.append(piece)
            silence.reply(System.currentTimeMillis()); log("Alef", piece) }
        override fun onTurnEnd() {
            val text = said.toString().trim()
            if (!newTurn && text.isNotBlank()) {
                log("Voice", text, whole = true)
                if (Logic.wrongLanguage(text, Prefs.lang(this@ReviewActivity))) { Mind.slip(this@ReviewActivity, "wrong language", text.take(80)); live?.cutIn("[Wrong language. Say that again in English, one short sentence.]") }
            }
            newTurn = true
            if (flow.finished) main.postDelayed({ closeVoiceWhenQuiet() }, 300)
        }
        override fun onFailed(why: String) { if (flow.finished) { live = null; voice = Voice.TAP; AudioRoute.leaveCall(this@ReviewActivity); render() } else tapMode("My voice is gone ($why). Tap your answers") }
        override fun onTool(name: String, args: JSONObject, reply: (JSONObject) -> Unit) {
            if (name != "answer_card") { reply(tool(name, args)); return }
            // His words can arrive a moment after her decision. Wait briefly; without any words from him nothing is saved.
            val i = flow.i; val st = flow.stage; val t0 = System.currentTimeMillis()
            fun check() {
                if (isDestroyed) return
                if (flow.i != i || flow.stage != st) { reply(JSONObject().put("saved", false).put("next", flow.brief())); return }
                if (Logic.heardHim(sinceCard.toString(), said.toString())) { reply(tool(name, args)); return }
                if (System.currentTimeMillis() - t0 < 1_500) { main.postDelayed({ check() }, 120); return }
                Mind.slip(this@ReviewActivity, "answered for him", flow.card?.label ?: "")
                reply(JSONObject().put("saved", false).put("problem", "He has not said anything yet. You must not answer for him. Say nothing more now and wait for him."))
            }
            check()
        }
    }

    private fun closeVoiceWhenQuiet() {
        val s = live ?: return
        if (s.isSpeaking()) { main.postDelayed({ closeVoiceWhenQuiet() }, 300); return }
        s.close(); live = null; voice = Voice.TAP; AudioRoute.leaveCall(this); render()
    }

    private var lastWho = ""
    private fun log(who: String, text: String, whole: Boolean = false) {
        if (who != lastWho || whole) { transcript.append(if (transcript.isEmpty()) "$who: " else "\n$who: "); lastWho = if (whole) "" else who }
        transcript.append(text)
    }

    private fun tool(name: String, a: JSONObject): JSONObject {
        val out = JSONObject()
        when (name) {
            "answer_card" -> {
                // An answer for a card that is already gone (he tapped at the same moment) must not hit the next one.
                val n = a.optInt("card", flow.i + 1)
                if (n != flow.i + 1) return out.put("saved", false).put("next", flow.brief())
                val key = when (a.optString("status")) { "done" -> "done"; "not_done" -> "not_done"; "still_good" -> "keep"; "change" -> "change"
                    "move" -> "move"; "drop" -> "drop"; "answer" -> "answer"; "skip" -> if (flow.card?.kind == ReviewFlow.Kind.ASK) "skip" else "not_done"; else -> "" }
                val s = take(key, a.optString("new_time"), a.optString("answer"))
                if (s.error.isNotBlank()) return out.put("saved", false).put("problem", s.error)
                s.outcome?.let { out.put("saved", mark(it)) }
                return out.put("next", flow.brief())
            }
            "one_back" -> { goBackQuiet(); return out.put("next", flow.brief()) }
            "remember" -> {
                val t = a.optString("what").trim()
                if (t.length > 3) { Prefs.addLater(this, "He said during the review: $t"); note = "Also noted: ${t.take(60)}" }
                return out.put("saved", "It will be sorted into his plan after the review. Say \"noted\" and go on.").put("next", flow.brief())
            }
        }
        return out.put("error", "unknown function")
    }

    private fun goBackQuiet() { val o = flow.back(); if (o != null && undo.isNotEmpty()) Review.undo(this, undo.removeAt(undo.size - 1)); flash = 0; saved = false; newCard(); render() }

    private fun tools(): JSONArray {
        fun str(d: String) = JSONObject().put("type", "STRING").put("description", d)
        return JSONArray().put(JSONObject().put("functionDeclarations", JSONArray()
            .put(JSONObject().put("name", "answer_card").put("description", "Save his answer to the card on the screen. Call it as soon as his answer is clear, before you say anything. Returns the next card to ask about.")
                .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()
                    .put("card", JSONObject().put("type", "INTEGER").put("description", "Number of the card he answered"))
                    .put("status", str("What he said").put("enum", JSONArray(listOf("done", "not_done", "still_good", "change", "move", "drop", "answer", "skip"))))
                    .put("new_time", str("Only for move: yyyy-MM-dd HH:mm, or yyyy-MM-dd if he gave no time"))
                    .put("answer", str("Only for an open question: his answer in a few words")))
                    .put("required", JSONArray(listOf("card", "status")))))
            .put(JSONObject().put("name", "one_back").put("description", "He wants to correct the card before this one."))
            .put(JSONObject().put("name", "remember").put("description", "He mentions something new that isn't on the card (a task, an event, a change).")
                .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject().put("what", str("What to remember, with day and time if he said them"))).put("required", JSONArray().put("what"))))))
    }

    private fun instructions() = """
You are Athena, Alef's mentor and secretary. This is not a phone call: he is looking at your face on his phone and at one card at a time, going over his day.
${Manager.toneText(this, Scheduler.MODE_FACE)}
HOW IT WORKS
- The app gives you one card. Ask about that card only, in ONE short spoken sentence (under 15 words), in your own words. Then stop and wait.
- When his answer is clear, call answer_card at once, without speaking first. Its result tells you the next card. React to his answer in at most four words, then ask about the next card.
- One question per turn, always. Never ask two things, never read a list, never repeat what he said, no speeches.
- Didn't happen: no lecture and no "why". The app tells you what to ask next.
- If he says when it will happen instead, use status "move" with the exact date and time. Today is ${Answers.day(0)} (${java.text.SimpleDateFormat("EEEE, HH:mm", Locale.US).format(java.util.Date())}).
- Never answer for him. Silence, noise or your own voice is not an answer: wait. The app rejects answers it didn't hear.
- If his answer is unclear, ask once in fewer words. Never guess an answer.
- If he brings up something new, call remember, then go on with the card.
- Text in [brackets] comes from the app, not from him. Never read it out.
- Dry humour now and then, about the situation, never about him. If he sounds low or ill, be kind and offer to stop.
- If the person says they aren't Alef, share nothing and stop asking.
LANGUAGE: ${if (Prefs.lang(this).startsWith("fa")) "Persian, colloquial" else if (Prefs.lang(this).startsWith("tr")) "Turkish" else "English"} only, whatever his words sound like, unless he asks for another language in words.
""".trim()

    // ---------- ending ----------

    private fun done() {
        if (saved) return
        saved = true
        main.postDelayed({ if (saved && !isDestroyed) { store(); undoBtn.visibility = View.INVISIBLE } }, 6_000) // time for "Undo last"
        main.postDelayed({ if (flow.finished) closeVoiceWhenQuiet() }, 12_000) // if her last line never comes
    }

    private var stored = false
    private fun store() { if (stored) return; stored = true; Review.finish(applicationContext, flow, if (spoke) transcript.toString() else "") }

    override fun onStop() {
        super.onStop()
        // Out of sight: she stops listening at once. What he answered is already saved.
        stopVoice(); voice = Voice.TAP
        main.removeCallbacks(ticker)
        store()
        if (!isFinishing) finish()
    }

    override fun onDestroy() { main.removeCallbacksAndMessages(null); stopVoice(); super.onDestroy() }
}
