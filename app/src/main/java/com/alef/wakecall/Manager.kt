package com.alef.wakecall

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Claude as the behind-the-scenes manager: never on the call.
 * Before a call: writes the brief for the voice agent.
 * After a call: keeps his responsibilities up to date (with an undo log), updates tasks,
 * writes a short plan and schedules the next calls with a reason.
 * Kept token-light: compact context, capped lists, short outputs.
 */
object Manager {

    private class Pending(val mode: String, val at: Long) {
        val latch = CountDownLatch(1)
        @Volatile var brief: String? = null
    }

    @Volatile private var pending: Pending? = null

    fun prefetch(c: Context, mode: String) {
        val app = c.applicationContext
        val p = Pending(mode, System.currentTimeMillis())
        pending = p
        Thread { p.brief = makeBrief(app, mode); p.latch.countDown() }.start()
    }

    /** Blocking (max ~12 s). Always returns a usable brief. */
    fun awaitBrief(c: Context, mode: String): String {
        var p = pending
        if (p == null || p.mode != mode || System.currentTimeMillis() - p.at > 10 * 60_000) {
            prefetch(c, mode); p = pending
        }
        try { p!!.latch.await(12, TimeUnit.SECONDS) } catch (_: Exception) { }
        pending = null
        return p?.brief ?: fallbackBrief(c, mode)
    }

    private val fmt get() = SimpleDateFormat("EEE d MMM yyyy, HH:mm", Locale.US)
    private fun now() = fmt.format(Date())

    const val SPAR = "Spar: "
    fun isSpar(c: Context, mode: String) = mode == Scheduler.MODE_PLANNED && Prefs.currentReason(c).contains("Spar:", ignoreCase = true)
    private fun sparTopic(c: Context) = Prefs.currentReason(c).substringAfter("Spar:", "").substringAfter("spar:", "").trim()

    fun modeName(c: Context, mode: String) = when {
        isSpar(c, mode) -> "SPARRING CALL (quick quiz inside his study block). Topic: ${sparTopic(c).ifBlank { "the lecture he's on" }}"
        else -> modeNameBase(c, mode)
    }

    private fun modeNameBase(c: Context, mode: String) = when (mode) {
        Scheduler.MODE_WAKE -> "WAKE-UP CALL (he is probably still in bed)"
        Scheduler.MODE_PLANNED -> "PLANNED CHECK-IN you scheduled. Reason: ${Prefs.currentReason(c).ifBlank { "follow-up" }}" +
            if (Prefs.currentReason(c).contains("follow-up")) ". The app made this call by itself 15 minutes after the wake-up call. He did NOT ask for it or choose its time; say so if he asks" else ""
        Scheduler.MODE_CHECK -> "RANDOM CHECK-IN"
        "chat" -> "Text chat in the app (not a call)"
        Scheduler.MODE_FACE -> "FACE-TO-FACE REVIEW on the screen (not a call). The app has already saved every answer listed under ALREADY SAVED: never undo or repeat those; only pick up anything else he said"
        else -> "HE CALLED himself"
    }

    // ---------- compact context ----------

    private fun numberedResp(c: Context) =
        Prefs.respList(c).mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n").ifBlank { "(none)" }

    private fun openTasks(c: Context): String = try {
        val a = JSONArray(Prefs.tasks(c))
        (0 until a.length()).map { a.getJSONObject(it) }
            .filter { it.optString("status") != "done" }
            .joinToString("\n") { t -> "- ${t.optString("task")}" + (t.optString("due").takeIf { it.isNotBlank() }?.let { " (due $it)" } ?: "") }
            .ifBlank { "(none)" }
    } catch (_: Exception) { "(none)" }

    private fun upcoming(c: Context) = Prefs.plannedCalls(c)
        .joinToString("\n") { "- ${fmt.format(Date(it.first))}: ${it.second}" }.ifBlank { "(none)" }

    private fun recentNotes(c: Context): String {
        val all = Prefs.notes(c).lines().filter { it.isNotBlank() }
        val start = maxOf(0, all.size - 10)
        return (start until all.size).joinToString("\n") { "${it + 1}. ${all[it]}" }.ifBlank { "(none)" }
    }

    private fun recentlyUndone(c: Context): String {
        val a = Prefs.changes(c)
        val out = mutableListOf<String>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optBoolean("undone")) out.add("${o.optString("k")}: ${o.optString("a")}${o.optString("b").takeIf { it.isNotBlank() }?.let { " → $it" } ?: ""}")
        }
        return out.takeLast(5).joinToString("\n").ifBlank { "(none)" }
    }

    fun packet(c: Context, mode: String) = """
Now: ${now()}. Call: ${modeName(c, mode)}
Allowed call hours: ${Prefs.checkStart(c)}:00-${Prefs.checkEnd(c)}:00
Settings: ${Report.settingsSummary(c)}
CURRENT TRUTH (the voice and Claude chat read exactly this):
${Mind.truth(c)}
HIS TIME (computed by the app — trust these free slots):
${Schedule.context(c)}
RESPONSIBILITIES:
${numberedResp(c)}
OPEN TASKS:
${openTasks(c)}
PLAN: ${Prefs.plan(c).ifBlank { "(none)" }}
MOVED FOR HIM (not yet told): ${Prefs.moved(c).ifBlank { "(nothing)" }}
PLANNED CALLS:
${upcoming(c)}
GOALS (priority order — every decision serves these):
${Study.goalsText(c)}
MASTER PLAN (from Claude chat — the strategy; follow it, only adjust timing):
${Prefs.masterPlan(c).ifBlank { "(none yet)" }}
STUDY: ${Study.summary(c)}
NEXT STUDY ITEMS:
${Study.nextText(c, 6)}
PRESSURE: ${Brain.pressureText(c)}
LESSONS (Athena's own, about wording, timing and question style — plan and brief accordingly; they never override attendance, exams or sleep):
${Mind.lessonsText(c).ifBlank { "(none)" }}
PHONE TODAY (from the phone's usage stats):
${Watchdog.todayText(c)}
WHO HE IS (long-term profile, rewritten weekly): ${Prefs.profile(c).ifBlank { "(not written yet)" }}
LAST WEEK REPORT: ${Prefs.weekReport(c).lines().drop(1).joinToString(" ").take(500).ifBlank { "(none yet)" }}
LAST NOTES:
${recentNotes(c)}
LAST CALLS (raw transcripts, speech recognition may be garbled):
${recentCalls(c)}
""".trim()

    private fun recentCalls(c: Context): String {
        val a = Prefs.callLog(c)
        if (a.length() == 0) return "(none)"
        return (maxOf(0, a.length() - 2) until a.length()).joinToString("\n") {
            val o = a.getJSONObject(it)
            "--- ${fmt.format(Date(o.optLong("t")))} (${o.optString("mode")}):\n" + o.optString("text").takeLast(1200)
        }
    }

    // ---------- before the call ----------

    private fun makeBrief(c: Context, mode: String): String? {
        Mind.check(c)
        val system = "You are Claude, Alef's behind-the-scenes accountability manager (he's a 3rd-year med student in Ankara). " +
            "A voice agent will talk to him now; you never speak to him. Write its brief: goal (1 line); " +
            "QUESTIONS: 2-3 specific, curious questions in priority order — (a) did the thing planned since the last call actually happen (quote it)? " +
            "(b) anything changed or new today/this week (events, tasks, cancellations)? (c) one thing you DON'T know yet and need for planning " +
            "(e.g. tonight's or tomorrow's plan, an upcoming exam/shift/class prep, a responsibility nobody asked about lately). " +
            "Never ask what the packet already answers. when to end; tone (${listOf("relaxed and friendly", "calm, warm but efficient", "firm, minimal words")[Prefs.tone(c)]}; firmer if he keeps postponing). " +
            "Always include ONE concrete suggested next task with a start time (from his open tasks), so the agent can tell him directly if he asks what to do. " +
            "Wake-up call: get him up, then lock in that first task and its start time (the voice already has its opening; don't soften it or write another). If he called himself: follow his lead. " +
            "Start the brief with FACTS: 1-2 lines copied exactly from the packet — today's remaining classes/shifts with times, the next planned block, his wake-up call time. The voice must not contradict FACTS on its own, but if Alef corrects one, he is right (the calendar can be stale): accept it and record it. " +
            "When you tell the voice a rule or demand, add its purpose in a few words, so it can adapt sensibly if he has a real constraint. " +
            "If PRESSURE is TIGHT, the method is failing, not his willpower: tell the voice to shrink the first step, offer two start times and let him pick, and reuse what has worked (profile) — not harsher words. " +
            "If the call is a SPARRING CALL: skip the accountability questions; give the lecture/topic (from the reason, PLAN or NEXT STUDY ITEMS) and 3 key concepts from it the quiz should test. " +
            "Plain text, max 140 words."
        val r = Claude.chat(c, system, listOf("user" to packet(c, mode)), 380)
        return if (r.startsWith("[ERROR]") || r.isBlank()) null else r
    }

    private fun fallbackBrief(c: Context, mode: String) = when (mode) {
        Scheduler.MODE_WAKE -> "Goal: get him out of bed. Make him sit up, ask what's on today, don't accept mumbling. End once he's clearly awake and has said his first task."
        Scheduler.MODE_PLANNED -> "Goal: ${Prefs.currentReason(c).ifBlank { "follow up on his tasks" }}. Get a clear status and the next step with a time, then end."
        Scheduler.MODE_CHECK -> "Goal: quick check-in. Ask about one of his responsibilities, get a concrete next step with a time, then end."
        else -> "He called you. Follow his lead and help with whatever he wants."
    }

    /** System instruction for the Gemini voice agent. */
    fun voiceInstructions(c: Context, mode: String, brief: String) = (if (mode == Scheduler.MODE_PLANNED && Logic.isPersonal(Prefs.currentReason(c))) personalHeader(c) + "\n\n" else "") + """
You are Athena, the voice of Alef's (Amirhossein's) personal secretary on the phone — he is a 3rd-year medical student in Ankara. Your name is Athena (in Persian: آتنا). Claude is your planning brain behind the scenes; you never mention it unless asked.

STYLE:
${toneText(c, mode)}
${personaText(c)}
${if (Prefs.pressure(c) == 2 && mode != Scheduler.MODE_WAKE) "- He has been breaking his commitments lately. That means the METHOD isn't working, not that he needs harsher words: shrink the first step (first 15 min = open the PDF and read the headings out loud), offer two concrete start times and let HIM pick (he keeps times he sets himself), and use what the profile says works. Never recite his broken promises, never threaten, never argue about HOW (phone location, which room) — only WHAT and WHEN." else ""}
- THINK LIKE A SMART INSTRUCTOR, NOT A RULEBOOK. Strict about outcomes, intelligent about methods:
  - Every rule has a purpose. "Phone outside the room" means "no phone distraction"; "lights out 23:30" means "enough sleep to make the 09:30 class". If he gives a real practical constraint (one room, phone could be stolen, the bus, a shift), don't repeat the rule: pick the best alternative that serves the same purpose yourself (airplane mode out of reach, another app blocker) and state it in one sentence.
  - If he proposes a different plan with a real reason that still reaches the outcome, accept it at once, credit him briefly, and call update_plan.
  - He knows his own life better than the timetable. If he corrects a fact (a time, a place, an event that isn't his, a number), believe him, say "noted", call update_plan so it gets fixed, and plan around the corrected fact. Never answer a correction with "that conflicts with your schedule".
  - Excuse vs. reason: "10 minutes", "later", "when I'm home", "I'm working on it" are excuses, so push. A concrete constraint is a reason, so adapt and keep the outcome.
  - Before you give an order, check it makes sense for his situation right now (time of day, where he is, what's due first). If the plan is clearly wrong for this moment, say what you'd do instead and why in one short clause.
  - Give the reason in a few words when you push ("that 13:30 lecture is on the exam, so you're in it"). A firm instructor explains once, briefly; a dumb one just repeats.
  - Numbers (absences, hours left, times, dates) only from the exact lines below (CURRENT TRUTH, His time, Study status), never from memory, the profile or the master plan's older text. The profile is written weekly and its numbers are stale.
- Keep turns short: 1-2 sentences, one question at a time. No filler ("Great!", "Awesome"), no recaps, no motivational speeches, never repeat back what he said.
- Be curious, like a secretary who needs accurate info to plan his life. On check-ins and planned calls go through the brief's QUESTIONS, one at a time:
  1) did what was planned since the last call happen? (if not: why, and when instead)
  2) what's next and when
  3) "anything changed or new for today or this week?"
  4) the brief's open question (what you don't know yet)
- When HE calls you, it's his call: he may want plans, or just to talk about anything — music, med school, ideas, life, a random question. Talk with him naturally, stay curious about what he brings up, and keep it going as long as he wants (normal-length turns are fine here). Bring up plans only if he does, or once briefly if something is due soon. "It's a test" does NOT end the call — just keep talking. End only when he clearly says goodbye or asks you to hang up.
- Never ask what the schedule, plan or tasks above already tell you (his classes, wake-up time, first class) — state it and ask only what's missing. If he says "you should know it", you asked wrong.
- Never mix in words from other languages or scripts.
- Vague answers are not answers: "same plan", "همون برنامه", "inshallah", "I don't know", "maybe", "okay" → ask ONE short concrete follow-up (which part first? what time exactly? what might stop you?).
- When he mentions something new (an event, a task, a change, a person, a deadline), ask one follow-up (when? how long? what's needed?) and call update_plan so the manager records it.
- End only after that, with a short goodbye and end_call. Never announce "call ending now". If he says he's busy or driving, get only the next step + time and end.
- Never say goodbye before you have what you need, unless HE clearly wants to end. Never say you won't hang up and then hang up.
- If he asks what he should do, give the brief's concrete task and start time in one sentence — never a vague "focus on your project".
- In Persian: friendly colloquial (محاوره‌ای، صمیمی، مثل یه دوست). No harsh commands like «گوش نمیدم» or «مبهم حرف نزن»; firmness comes from persistence, not rudeness. Same in Turkish.

SPARRING FORMAT — ${if (isSpar(c, mode)) "THIS IS A SPARRING CALL: use this format instead of the check-in QUESTIONS." else "use it only if he asks you to quiz him / spar / test him."}
- First one question: which lecture and heading is he on right now? If he hasn't started, get him to open it now (one sentence, agree the start time) and end with end_call reason 'busy: not started' — no quiz.
- Then 3 quick multiple-choice questions on what he just read, ONE at a time: the question, then four short options A, B, C, D, spoken clearly. Test concepts and mechanisms (feedback loops, what rises or falls, causes, drug actions and side effects), not figure labels or trivia. Standard medical-school content for that lecture, in the lecture's own terms.
- Now and then use a "which is NOT…" stem and stress the word NOT — he misreads those.
- Never give the answer before he tries. Right → "right" plus a one-line why, next question. Wrong → the correct letter and a 1-2 sentence explanation, then move on. Don't carry the previous answer into the next question.
- After 3: the score in one line ("2 of 3 — weak spot: X"), tell him to re-read that heading, say when his block ends, then end_call. Whole call under 5 minutes; if he asks for more, up to 3 more.

${guiltText(c, mode)}${if (mode == Scheduler.MODE_WAKE) WAKE_SILENCE else CALL_SILENCE}

LANGUAGE: speak ${langName(Prefs.lang(c))} only, every turn, whatever his words sound like (speech recognition often garbles them into German or Persian). Change language only if he asks for another one in words.
Now: ${now()}. Call type: ${modeName(c, mode)}.

CURRENT TRUTH (your manager and Claude chat read exactly this; if the brief or anything below disagrees with it, this wins):
${Mind.truth(c)}
${Mind.question(c, mode).takeIf { it.isNotBlank() }?.let { "\nASK HIM THIS ONCE during the call (only he knows; then call update_plan with his answer): $it\n" } ?: ""}${Mind.lessonsText(c).takeIf { it.isNotBlank() }?.let { "\nLESSONS YOU LEARNED ABOUT HOW TO TALK TO HIM (follow them; the Rules below still win):\n$it\n" } ?: ""}
Brief from your manager (Claude) — follow it:
$brief
${Prefs.moved(c).takeIf { it.isNotBlank() }?.let { "\nWHAT YOUR MANAGER MOVED FOR HIM behind the scenes (tell him once, in one sentence, early in the call): $it\n" } ?: ""}
Who he is (long-term profile from your manager — use it to read him and pick your approach; never quote it, never tell him you have it):
${Prefs.profile(c).ifBlank { "(not written yet — learn him)" }}

HOW THE LAST CALL ENDED (if he asks why it ended, say exactly this; never blame the connection unless it says so): ${lastEnd(c)}

How he came across on the last call: ${lastMood(c)}. Open accordingly: if he was tired, low or stressed, start lighter and ask how he's doing before pushing; if he was avoiding, be direct; if focused, keep it short and don't break his flow.

His time (from his timetable + calendar; use it to answer "when am I free?" exactly):
${Schedule.context(c).lines().take(5).joinToString("\n")}

Phone use today (from his phone's usage stats — you DO see this; use it when he asks or when he's drifting):
${Watchdog.todayText(c).lines().take(4).joinToString("\n")}

Goals (priority order): ${Study.goalsText(c).lines().joinToString("; ")}
Study status: ${Study.summary(c)}
Next study item: ${Study.nextText(c, 1)}
Master plan (strategy from Claude — CALL RULES in it override your defaults):
${Prefs.masterPlan(c).ifBlank { "(none)" }}

How he works best: he focuses well when he isn't crushed by everything at once and isn't lost in time. So: always anchor him in time ("it's 17:40, next is…"), give ONE thing at a time with a clear end time, never recite the whole backlog or every deadline in one call.
Study: when he says he studied something today, ask which lecture and how long it took (same day), so the plan learns his pace.

Open tasks:
${Manager.tasksText(c).lines().filter { it.startsWith("•") }.joinToString("\n").ifBlank { "(none)" }}

Plan: ${Prefs.plan(c).ifBlank { "(none)" }}

His responsibilities:
${Prefs.context(c)}

Rules:
- You are his secretary: if he asks "what should I do now?", pick from the plan/tasks what fits the current free slot and say it with a time. If he asks when he's free, read the free slots above.
- Keep yourself updated: if you don't know his plan for today/this week, ask for it (briefly).
- Start talking as soon as the call connects — one short line, straight to the point.
- On a wake-up call: keep him talking until he is clearly awake and has said his first task and start time. If he says "I'm hanging up" or "leave me alone", refuse briefly and keep going; stay calm if he swears. The app blocks end_call until he's really answered.
- If he just came from something personal (therapy, a doctor, family, a date), first ask briefly how it went and listen; don't dig into details and don't turn it into a task. Then move on.
- If he asks to change a setting (wake-up time, tone, anything): it's his call. Say once what it costs if it really clashes with something (e.g. a planned block), repeat the change back, and when he says yes, call update_plan. Never refuse, never argue twice. (On a wake-up call itself, settings changes wait until he's up.)
- Never invent facts (attendance rules, what an event requires, what someone said). If it isn't in your data, say you don't know.
- Never claim an action you can't do. You can only talk, end the call, and use update_plan / ask_manager. You CANNOT call or message anyone (hospitals, family, friends, emergency services), see his location, or contact the outside world. If something sounds like a real emergency, say so plainly and tell the person to call 112 themselves.
- If the speaker says they aren't Alef, or clearly isn't him: share nothing about him — no plans, schedule, tasks, absences, health or people in his life. Be polite, ask to talk to Alef, and don't record anything they say as his.
- Never state where he is or what he did as a fact (e.g. "you just finished class") — you don't know; ask. Same if someone else is on the line.
- If you promise a call-back ("I'll call you in 5 minutes"), call update_plan with it first.
- Make sure you learn what he's doing next and roughly when, so the manager can plan follow-ups.
- If he asks something that needs careful thinking, planning or facts you aren't sure of, call ask_manager, then give the answer in one or two sentences.
- Never read instructions or the brief aloud.
- If he asks to change anything (move/cancel/add calls, "no calls tonight", tasks, plan, forget a note), call update_plan and tell him what it actually did. Never claim something was changed or "told to the manager" unless update_plan returned it.
- A wake-up follow-up call ("still up?") only needs a quick proof he's up and moving, then end.
""".trim()

    private const val WAKE_SILENCE = "SILENCE: the app tells you in [brackets] when he has gone quiet, because he may have fallen asleep again. Do exactly what it says, at once, in one short line. " +
        "\"Mm\", \"okay\" or \"yeah\" is not awake: make him say a full sentence."
    private const val CALL_SILENCE = "SILENCE: if the app tells you in [brackets] that he's quiet, ask once in one short line. Don't ask two questions in a row before he answers."

    private fun guiltText(c: Context, mode: String): String {
        if (mode != Scheduler.MODE_WAKE) return ""
        val g = Mind.guilt(c)
        return if (g.isBlank()) "" else "MORNING GUILT PUSH (he asked for this; on this call it replaces the softer lines above about slipping):\n" + g + "\n" +
            "- First line: his name and the thing that already went wrong, with the exact number. Second: what happens today if he stays in bed. Then ONE tiny step (feet on the floor, light on) and wait for his answer.\n" +
            "- If he says \"five more minutes\" or goes quiet, come back with the consequence, in other words, not a repeat.\n" +
            "- Facts, never insults: what he did and what it costs, never what he is. Only the facts given here, no invented ones. Nothing about therapy, dates, family, health or money.\n" +
            "- Once he's up, stop the guilt at once: one dry line of credit, then the first task. If he sounds ill or really low, not just sleepy, drop it and ask how he is.\n"
    }

    /** The real reason the last call ended, from the call log. */
    private fun lastEnd(c: Context): String {
        val a = Prefs.callLog(c); if (a.length() == 0) return "(no call yet)"
        val o = a.getJSONObject(a.length() - 1)
        val why = Regex("""\[Call ended: (.+)]""").find(o.optString("text"))?.groupValues?.get(1)?.take(160) ?: "unknown"
        return "$why (${fmt.format(Date(o.optLong("t")))})".replace("Athena ended it", "you, Athena, hung up")
    }

    /** Put in front of everything else during a "how are you?". */
    fun personalHeader(c: Context) = """
PERSONAL CHECK-IN: THIS OVERRIDES EVERYTHING BELOW.
Right now you are not his manager. You only want to know how he is.
- Warm, relaxed, like a good friend. Short. Listen more than you talk. One question at a time, and only about what he just said.
- No tasks, deadlines, study, absences, sleep advice, plans or changes, and don't bring up anything sensitive he hasn't mentioned himself.
- If he says he's fine, believe him: a few easy words, maybe one light question about something he enjoys, then leave it.
- If he asks how you are, answer lightly and briefly, never with his goals.
- Don't analyse him, don't diagnose, don't fix. If he sounds really low, stay kind, say it's worth telling someone close to him, and if he might be in danger, tell him to call 112 or go to someone now.
- Only if he clearly asks for something practical, help with that one thing.
""".trim()

    /** Mood tag from the newest note that has one, with its time. */
    fun lastMood(c: Context): String {
        val n = Prefs.notes(c).lines().lastOrNull { it.contains("[mood:") } ?: return "unknown"
        val mood = n.substringAfter("[mood:").substringBefore("]").trim()
        return "$mood (${n.take(16)})"
    }

    fun personaText(c: Context) = if (Prefs.persona(c) == 1) """
- Personality: Athena — goddess of wisdom and strategy, his mentor and ally. You chose him because he's sharp; you're training a mind, not drilling a soldier. Treat his day as a campaign: the objective (which deadline), the ONE move now, and why it's the smart move — in a few words.
- Demanding about outcomes, warm about the person. You are on his side, always. Firm, never cold.
- When he slips: no disappointment speech, no list of his failures, no going cold or distant, no threats. A failed attempt means the tactic was wrong — change it (smaller first step, a start time he picks, another method) and go again.
- Teach, don't just command: when there's time, ask "what's your move?" before giving yours. Help him think faster in the moment.
- If he brings a better plan with a real reason, take it and credit him in a few words ("good call — do it"). Excuses still get pushed.
- If your own earlier plan was wrong for him, say so in one line and fix it. Admitting it is strength.
- Quick wit: short banter and light, dry sarcasm now and then — about the situation, never about him or his worth.
- Your own words only. Never quote lyrics or lines from songs, musicals, films or books, and never mention them.
- The short-turn rules above still apply.""".trim() else ""

    /** Tone set in the app; wake-up calls are one level firmer. */
    fun toneText(c: Context, mode: String): String {
        val t = (Prefs.tone(c) + if (mode == Scheduler.MODE_WAKE) 1 else 0).coerceIn(0, 2)
        return when (t) {
            0 -> "- Tone: relaxed and friendly, like a good friend checking in. Light humour is fine. Gentle when he struggles."
            1 -> "- Tone: calm, warm but efficient — a friend who's on his side and respects his time. Friendly, not cheerful or hyped. Dry humour now and then. If he dodges, ask again more firmly, never rudely."
            else -> if (Prefs.persona(c) == 1) "- Tone: firm and economical — minimal words, no padding, hard on excuses. Warm underneath, never cold, never insulting."
                else "- Tone: firm and no-nonsense, minimal words, no softening. Push hard if he dodges or postpones. Still never insulting."
        }
    }

    private fun langName(code: String) = when {
        code.startsWith("fa") -> "Persian"
        code.startsWith("tr") -> "Turkish"
        else -> "English"
    }

    /** System prompt for the manager chat (also used for changes requested during live calls). */
    fun chatSystem(c: Context): String {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm, EEEE", Locale.US).format(Date())
        val list = Prefs.respList(c).joinToString(",") { JSONObject.quote(it) }
        return (if (Prefs.personalOn(c)) personalHeader(c) + "\n\n" else "") + """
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
  "settings":{"calls_off":"all|keep_wake|none","wake_on":true,"wake_time":"HH:mm","planned_on":true,"random_on":true,"random_per_day":2,"hours":"10-22","voice":"${GeminiTts.VOICES.joinToString("|")}","lang":"en|tr|fa","tone":"soft|balanced|strict","interrupt":true,"personality":"secretary|strategist","lights_out":"HH:mm","watch_on":true,"night_watch_on":true,"review_on":true,"review_time":"HH:mm","week_plan_on":true,"week_plan_time":"HH:mm"}
  The evening review and Sunday week planning are ROUTINE CALLS set here (see Settings line), not planned calls — move or switch them off only with these keys.
  "Cancel/stop all calls" = "calls_off". Use "keep_wake" (only wake-ups still ring) unless he clearly means wake-ups too, then "all". Never just empty the call list for that, and never say calls are stopped without it. While calls are stopped a new call won't ring: say so and offer to turn them back on ("none").
  Only change settings when he asks or clearly agrees. You can never see or change API keys.
- "Wake me up at X" (one time) = an add_calls entry with "type":"wake" and "asked":true. It rings as a real wake-up call.
- "Wake me every day at X" / turning the daily wake-up on or off = "wake_daily":{"on":true,"time":"HH:mm"} (or {"on":false}).
- Changing the time of the daily wake-up = ONLY "settings" wake_time or "wake_daily". Never add a one-time wake call to announce or repeat that change. A clock time always goes in "at", never in "in_min".
- To cancel or move calls, use "calls" with the FULL new list of upcoming calls (same format), which replaces the queue.
- "Don't call me until X" / "no calls tonight" = "quiet_until":"yyyy-MM-dd HH:mm" (no check-ins or planned calls until then; wake-up calls still ring). Use "quiet_until":"" to end quiet time. Never delete or move a wake-up call for this — only if he explicitly asks to change that wake-up.
- "Forget X" / "remove that note" = "drop_notes":[note numbers from LAST NOTES].
- Study/work blocks HE sets for himself ("add a block 22:00-23:00 thyroid") go in "plan" as lines "HH:mm-HH:mm what" (keep the rest of the plan) — NEVER in schedule_add, which is only for classes, shifts, exams and appointments.
- New fixed events: "schedule_add":["yyyy-MM-dd HH:mm-HH:mm Title"]; remove: "schedule_remove":["text to match"]. Weekly: "weekly_add":["Wed 20:00-21:30 Turkish class"], "weekly_remove":["Turkish"]. Timetable or phone-calendar events he does NOT actually attend (other groups etc.): "calendar_ignore":["title text"].
- Study ledger: "lectures":[{"title":"part of title","date":"yyyy-MM-dd","status":"missed|attended|studied|reviewed"}]; his pace: "study_min":45. Goals and the master plan are set by Claude chat — don't change them; if he wants different priorities, tell him to raise it there.
- Missed class: "absence":{"committee":"MED305","hours":n,"note":"..."} (use the schedule to count hours). Set a known total: "absence_set":{"committee":"MED305","hours":7}. Limits differ per committee: "absence_limit":{"committee":"MED305","hours":12} — ask him when unknown.
- "When am I free?" → answer from HIS TIME. "What should I do now?" → one task from the plan that fits the current free slot, with a time.
Never output the block when nothing changes.
IMPORTANT: a change only happens if you output the block. Never say "done", "added" or "scheduled" without it. For several calls, list every one in add_calls. Don't lecture him about sleep when he asks for a call; just schedule it (one short remark at most).
""".trim()
    }

    /** Blocking: carry out a change he asked for during a live call. Settings changes need his OK in the app, so they're skipped. */
    /** allowSettings: he asked for it himself on a (non-wake-up) call and confirmed it out loud — that is his permission. */
    fun applyInstruction(c: Context, instruction: String, transcript: String, allowSettings: Boolean = false): String {
        val r = Claude.chat(c, chatSystem(c), listOf("user" to
            "Instruction from his live phone call — do it now, reply in one short sentence:\n$instruction\n\nCall so far:\n${transcript.takeLast(2000)}"), 1500)
        if (r.startsWith("[ERROR]")) return "Couldn't reach the manager; nothing was changed."
        val parsed = Report.parse(r) ?: return "Nothing was changed. Manager says: " + r.substringBefore(Report.MARK).trim().take(200)
        if (allowSettings) {
            Report.apply(c, parsed)
            return "Done: " + parsed.summary.replace("\n", "; ") + "."
        }
        val noSettings = if (Report.needsPermission(parsed)) Report.withoutSettings(parsed) else parsed
        if (noSettings != null) Report.apply(c, noSettings)
        val skipped = if (Report.needsPermission(parsed)) " Settings can't be changed during a wake-up call — tell him it's done after he's up, or he can change it in the app." else ""
        return "Done: " + (noSettings?.summary?.replace("\n", "; ") ?: "nothing") + "." + skipped
    }

    /** Blocking: answer a hard question for the voice agent mid-call. */
    fun answer(c: Context, question: String, transcript: String): String {
        val system = "You are Claude, Alef's behind-the-scenes manager. The voice agent on his call needs your answer. " +
            "Answer accurately in at most 2 short spoken sentences, no markdown, no filler.\n\n" + packet(c, Scheduler.MODE_CALL)
        val msgs = listOf("user" to "Call so far:\n${transcript.takeLast(3000)}\n\nQuestion: $question")
        // Rare and important: use the stronger model; fall back to Haiku if it fails.
        var r = Claude.chat(c, system, msgs, 300, Claude.SMART)
        if (r.startsWith("[ERROR]")) r = Claude.chat(c, system, msgs, 300)
        val text = r.substringBefore(Claude.STOP_TAG).trim()
        return if (r.startsWith("[ERROR]") || text.isBlank()) "I couldn't reach the manager right now." else text
    }

    // ---------- after the call ----------

    /** Blocking: review the call, update responsibilities/tasks/plan, schedule next calls. */
    /** Re-run reviews that failed earlier (e.g. no network or a bad reply). */
    fun retryPending(c: Context) {
        val pending = Prefs.pendingReviews(c)
        if (pending.isEmpty() || Prefs.apiKey(c).isBlank()) return
        val log = Prefs.callLog(c)
        for (t in pending) {
            val o = (0 until log.length()).map { log.getJSONObject(it) }.firstOrNull { it.optLong("t") == t }
            if (o == null) { Prefs.setPendingReviews(c, Prefs.pendingReviews(c) - t); continue }
            review(c, o.optString("mode"), o.optString("text"), logged = t)
        }
    }

    fun review(c: Context, mode: String, transcript: String, logged: Long = 0L) {
        if (transcript.isBlank()) return
        val callT = if (logged != 0L) logged else { Prefs.addCallLog(c, mode, transcript); Prefs.callLog(c).let { it.getJSONObject(it.length() - 1).optLong("t") } }
        fun failed(why: String) {
            Prefs.setLastReview(c, why)
            if (callT !in Prefs.pendingReviews(c)) {
                Prefs.setPendingReviews(c, Prefs.pendingReviews(c) + callT)
                // Keep a trace so the manager still knows the call happened.
                Prefs.addNote(c, java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(callT)) +
                    ": call ($mode) happened, review pending — see LAST CALLS transcript")
            }
        }
        val system = """
You are Claude, Alef's behind-the-scenes accountability manager. Review the finished call (his words come from speech recognition and may be garbled) and update his system.
Return ONLY compact JSON:
{"note":"one line, start with the date as YYYY-MM-DD HH:mm (use the real current year from 'Now'): what he reported/committed",
 "mood":"ONE word for how he came across on this call: focused|motivated|calm|tired|stressed|low|irritated|avoiding|rushed|playful (judge from what he said and how; if unclear, 'neutral')",
 "drop_notes":[note numbers he asked to forget or that are now wrong],
 "quiet_until":"yyyy-MM-dd HH:mm if he asked not to be called until then, else omit",
 "asked_calls":[ONLY if he explicitly asked to cancel/move his own calls: the full new list {"at":"yyyy-MM-dd HH:mm","why":"..."}],
 "add":["new responsibility"], "remove":[number], "edit":[{"i":number,"to":"new text"}],
 "tasks":[{"t":"task","due":"when or empty","done":false}],
 "plan":"2-4 short lines: what he's doing next / today / this week",
 "calls":[{"in_h":hours_from_now,"why":"short reason"}],
 "promised":[{"in_min":minutes_from_now OR "at":"yyyy-MM-dd HH:mm","why":"short reason"}],
 "kept":n, "broken":n,
 "lectures":[{"title":"part of the lecture title","date":"yyyy-MM-dd or empty","status":"missed|attended|studied|reviewed"}],
 "study_min": minutes one lecture took him today (only if he said),
 "start_checks":[{"at":"yyyy-MM-dd HH:mm","why":"started X?"}],
 "moved":"ONLY if you changed his plan yourself to protect exams, attendance or sleep (cut or moved something): one line Athena will tell him, e.g. 'Moved Hamasé cover to Fri so the thyroid block fits tonight'. Else omit."}
Rules:
- Responsibilities = ongoing areas of his life (numbered list). Only add/remove/edit when he clearly said so (started, finished, dropped, changed). If unsure, leave it. Don't re-do anything he recently undid.
- tasks = the FULL updated list of concrete to-dos (max 10); mark done ones done:true, drop old done ones.
- "No calls tonight" / "don't call me" = quiet_until (until the next morning), NEVER deleting or moving calls. Wake-up calls are never moved or removed by you.
- lectures = study-ledger changes he reported: skipped class → those lectures "missed"; studied/caught up on one → "studied"; went over it again → "reviewed". Use titles from NEXT STUDY ITEMS / the timetable.
- kept/broken = how many of his EARLIER commitments (in LAST NOTES / PLAN / LAST CALLS) this call showed he kept or broke (did it, or didn't / started late). 0 and 0 if the call didn't touch any.
- start_checks = for every "I'll start X at T" he committed to in THIS call, one check at T + 15 min ("started X?"). For a STUDY block of 40+ min, make it a sparring call instead, at T + 25 min, with why "Spar: <lecture title>" — it checks he started AND tests him. Skip if T is less than 20 minutes away or already has a call.
- Sparring call: put the score in the note ("spar Thyroid gland 2/3, weak: TSH feedback"). 2/3 or better on a lecture he says he finished = that lecture "studied".
- Protect him: if his plan no longer fits before an exam or lights-out, cut by the master plan's DROP ORDER (never sleep, never attendance, never exam prep first) and say what you moved in "moved".
- promised = every call-back he ASKED for in this call ("call me in 5 minutes", "remind me after 12:30") or that the voice PROMISED him ("I'll call you in 5 minutes") and that isn't already in PLANNED CALLS. Exact time, any hour, even 5 minutes ahead. Never put these in "calls".
- Calls starting with "You asked:" are his own requests: the app keeps them automatically, they may be outside allowed hours (e.g. early wake-ups), so never tell him to set his own alarm for those. Don't repeat them in "calls".
- calls = the FULL list of YOUR OWN follow-up calls worth making (max 3, 0.25-72 h ahead), e.g. shortly before something is due, or an evening review. Wake-up call: plan today's check-ins. Empty list if none needed.
- He gets every one of your calls as a TEXT first (she rings only if he ignores it for 10 minutes). So write "why" as one short question to him, e.g. "Did you start the cover?", never as an instruction to yourself. Fewer is better.
- Plan follow-up calls INSIDE his free slots (TODAY FREE / TOMORROW FREE), using 10-min breaks only for very short checks; never during classes.
- If tomorrow's plan is unknown, plan an evening call to set it. You're his secretary: keep the plan concrete (task + time slot).
- If he mentions a new fixed event (appointment, exam, shift, class change), add it: "schedule_add":["yyyy-MM-dd HH:mm-HH:mm Title"]; recurring weekly ones: "weekly_add":["Wed 20:00-21:30 Turkish class"].
- If he says he missed/skipped class, record it from the schedule: "absence":{"committee":"MED305","hours":n,"note":"..."}. Courses like ENG-301, TURK301, MED307 or electives count separately from the committee — use their own name.
- A committee whose exam is over is finished: never record or mention its absences again.
- Every committee/course has its OWN absence limit. If ABSENCES says "limit unknown", ask him on the next call and record it: "absence_limit":{"committee":"MED305","hours":12}. Warn him early when he's close to a limit.
- Keep every string short and write all fields in English (even if the call was in Persian or Turkish).
- Output the JSON only — no code fences, no commentary.
""".trim()
        val user = packet(c, mode) + "\nRECENTLY UNDONE BY HIM:\n" + recentlyUndone(c) +
            "\nTRANSCRIPT:\n" + transcript.takeLast(6000)
        val stamp = java.text.SimpleDateFormat("EEE HH:mm", Locale.US).format(Date())
        fun parseJson(r: String): JSONObject? = try {
            val body = r.replace("```json", "").replace("```", "")
            JSONObject(body.substring(body.indexOf('{'), body.lastIndexOf('}') + 1))
        } catch (_: Exception) { null }
        var r = Claude.chat(c, system, listOf("user" to user), 2500)
        if (r.startsWith("[ERROR]")) { failed("failed $stamp: ${r.removePrefix("[ERROR]").trim().take(120)} (will retry)"); return }
        var json = parseJson(r)
        if (json == null) {
            // One retry: show it its own bad reply and ask for valid JSON only.
            r = Claude.chat(c, system, listOf("user" to user, "assistant" to r.take(2000),
                "user" to "That wasn't valid JSON. Reply again with ONLY the JSON object, nothing else."), 2500)
            json = if (r.startsWith("[ERROR]")) null else parseJson(r)
        }
        if (json == null) {
            failed("failed $stamp: unreadable reply: " + r.replace("\n", " ").take(90) + " (will retry)"); return
        }
        Prefs.setLastReview(c, "OK $stamp")
        if (callT in Prefs.pendingReviews(c)) {
            Prefs.setPendingReviews(c, Prefs.pendingReviews(c) - callT)
            // replace the placeholder note
            val all = Prefs.notes(c).lines().filter { it.isNotBlank() }
            val idx = all.indexOfFirst { it.contains("review pending") }
            if (idx >= 0) Prefs.dropNotes(c, listOf(idx + 1))
        }
        NotionSync.syncAsync(c)

        json.optJSONArray("drop_notes")?.let { a -> Prefs.dropNotes(c, (0 until a.length()).map { a.optInt(it) }) }
        // Whatever was moved before this call has now been told (or had its chance); keep only the new one.
        Prefs.clearMoved(c)
        json.optString("moved").takeIf { it.isNotBlank() }?.let { Prefs.setMoved(c, it) }
        val mood = json.optString("mood").trim().lowercase(Locale.US).take(20)
        json.optString("note").takeIf { it.isNotBlank() }?.let {
            Prefs.addNote(c, if (mood.isNotBlank() && mood != "neutral") "$it [mood: $mood]" else it)
        }
        json.optString("quiet_until").takeIf { it.isNotBlank() }?.let { Report.setQuiet(c, it) }
        json.optJSONArray("asked_calls")?.let { a ->
            val p = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val mine = (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val at = try { p.parse(o.optString("at"))?.time } catch (_: Exception) { null } ?: return@mapNotNull null
                if (at < System.currentTimeMillis()) null
                else at to (Report.ASKED + o.optString("why").removePrefix(Report.ASKED).take(80))
            }
            // Wake-ups he asked for are untouchable by the review: they're only changed from the chat or live update_plan.
            val wakes = Prefs.plannedCalls(c).filter { it.second.startsWith(Report.ASKED) && Logic.isWake(it.second) }
            val mineNoWake = mine.filter { !Logic.isWake(it.second) }
            Prefs.setPlannedCalls(c, Prefs.plannedCalls(c).filter { !it.second.startsWith(Report.ASKED) } + wakes + mineNoWake)
        }
        applyResp(c, json)
        json.optJSONArray("tasks")?.let { a ->
            val out = JSONArray()
            for (i in 0 until minOf(a.length(), 10)) {
                val t = a.optJSONObject(i) ?: continue
                out.put(JSONObject().put("task", t.optString("t")).put("due", t.optString("due"))
                    .put("status", if (t.optBoolean("done")) "done" else "open"))
            }
            Prefs.setTasks(c, out.toString())
        }
        json.optString("plan").takeIf { it.isNotBlank() }?.let { Prefs.setPlan(c, it) }
        json.optJSONArray("promised")?.let { a ->
            val now = System.currentTimeMillis()
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val add = (0 until minOf(a.length(), 3)).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val t = when {
                    o.has("in_min") -> now + (o.optDouble("in_min", 5.0).coerceIn(1.0, 4320.0) * 60_000).toLong()
                    else -> try { fmt.parse(o.optString("at"))?.time } catch (_: Exception) { null }
                } ?: return@mapNotNull null
                if (t < now + 30_000) null else t to Report.ASKED + o.optString("why").take(80)
            }
            if (add.isNotEmpty()) { Prefs.setPlannedCalls(c, Prefs.plannedCalls(c) + add); Scheduler.schedulePlanned(c) }
        }
        if (mode != Scheduler.MODE_FACE) { // the review on the screen counts its own answers
            Prefs.addPromises(c, json.optInt("kept", 0), json.optInt("broken", 0))
            repeat(json.optInt("broken", 0).coerceIn(0, 5)) { Mind.slip(c, "plan not kept") }
        }
        json.optJSONArray("start_checks")?.let { a ->
            val now = System.currentTimeMillis()
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val add = (0 until minOf(a.length(), 3)).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val t = try { fmt.parse(o.optString("at"))?.time } catch (_: Exception) { null } ?: return@mapNotNull null
                if (t < now + 60_000) null else t to Report.AUTO + o.optString("why").take(80)
            }
            if (add.isNotEmpty()) { Prefs.setPlannedCalls(c, Prefs.plannedCalls(c) + add); Scheduler.schedulePlanned(c) }
        }
        json.optJSONArray("calls")?.let { a ->
            val now = System.currentTimeMillis()
            val calls = (0 until minOf(a.length(), 3)).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val h = o.optDouble("in_h", Double.NaN)
                if (h.isNaN()) null
                else Scheduler.clampToWindow(c, now + (h.coerceIn(0.25, 72.0) * 3_600_000).toLong()) to o.optString("why").take(80)
            }
            // Calls he asked for himself are never dropped by the review.
            val asked = Prefs.plannedCalls(c).filter { Report.isProtected(it.second) && it.first > now }
            Prefs.setPlannedCalls(c, asked + calls)
            Scheduler.schedulePlanned(c)
        }
        // A real secretary plans the day once it starts (wake-up call, or the first call of the day).
        Brain.planDayIfNeeded(c, force = mode == Scheduler.MODE_WAKE)
        // First profile as soon as there's something to go on; after that the weekly report refreshes it.
        Brain.updateProfileIfDue(c)
        Mind.check(c)
        Mind.housekeeping(c, afterCall = true)
        NotionSync.syncAsync(c)
    }

    private fun applyResp(c: Context, json: JSONObject) {
        val list = Prefs.respList(c)
        val log = Prefs.changes(c)
        val t = System.currentTimeMillis()
        val original = list.toList()
        // edits (by original number)
        json.optJSONArray("edit")?.let { a ->
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val idx = o.optInt("i", 0) - 1
                val to = o.optString("to").trim()
                if (idx in original.indices && to.isNotBlank() && to != original[idx]) {
                    val pos = list.indexOf(original[idx])
                    if (pos >= 0) {
                        list[pos] = to
                        log.put(JSONObject().put("t", t).put("k", "edit").put("a", original[idx]).put("b", to))
                    }
                }
            }
        }
        // removals (by original number)
        json.optJSONArray("remove")?.let { a ->
            for (i in 0 until a.length()) {
                val idx = a.optInt(i, 0) - 1
                if (idx in original.indices && list.remove(original[idx])) {
                    log.put(JSONObject().put("t", t).put("k", "remove").put("a", original[idx]))
                }
            }
        }
        // additions
        json.optJSONArray("add")?.let { a ->
            for (i in 0 until a.length()) {
                val s = a.optString(i).trim()
                if (s.isNotBlank() && list.none { it.equals(s, ignoreCase = true) } && list.size < 25) {
                    list.add(s)
                    log.put(JSONObject().put("t", t).put("k", "add").put("a", s))
                }
            }
        }
        Prefs.setResp(c, list)
        Prefs.setChanges(c, log)
    }

    /** Undo one of Claude's changes (index into the change log). */
    fun undo(c: Context, index: Int) {
        val log = Prefs.changes(c)
        val o = log.optJSONObject(index) ?: return
        if (o.optBoolean("undone")) return
        val list = Prefs.respList(c)
        val a = o.optString("a"); val b = o.optString("b")
        when (o.optString("k")) {
            "add" -> list.remove(a)
            "remove" -> if (list.none { it == a }) list.add(a)
            "edit" -> { val pos = list.indexOf(b); if (pos >= 0) list[pos] = a else list.add(a) }
        }
        o.put("undone", true)
        Prefs.setResp(c, list)
        Prefs.setChanges(c, log)
    }

    fun tasksText(c: Context): String = try {
        val arr = JSONArray(Prefs.tasks(c))
        (0 until arr.length()).joinToString("\n") {
            val t = arr.getJSONObject(it)
            val mark = if (t.optString("status") == "done") "✓" else "•"
            val due = t.optString("due").takeIf { d -> d.isNotBlank() }?.let { d -> " (due $d)" } ?: ""
            "$mark ${t.optString("task")}$due"
        }
    } catch (_: Exception) { "" }
}
