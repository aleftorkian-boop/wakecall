package com.alef.wakecall

import java.util.Locale

/**
 * The order of a face-to-face review. The app owns the cards and the next question; the voice only says them.
 * No Android in here, so it can be tested off the phone.
 */
class ReviewFlow(val cards: List<Card>, private val today: String, private val tomorrow: String, private val nowMin: Int) {

    /** DID: was due, did it happen? PLAN: coming up, still good? ASK: an open question only he can answer. */
    enum class Kind { DID, PLAN, ASK }
    enum class Stage { FIRST, WHEN }

    /** due: "yyyy-MM-dd" or "yyyy-MM-dd HH:mm"; moves: how often it was already pushed to another day. */
    data class Card(val kind: Kind, val label: String, val due: String, val whenText: String, val moves: Int = 0)
    data class Option(val key: String, val label: String)

    /** what: done, moved, dropped, kept, answered, skipped. missed = it didn't happen when it should have. */
    data class Outcome(val card: Card, val what: String, val due: String = "", val note: String = "", val missed: Boolean = false)

    /** outcome != null: the card is finished. error: say this instead, nothing was saved. */
    data class Step(val outcome: Outcome? = null, val error: String = "")

    var i = 0; private set
    var stage = Stage.FIRST; private set
    private var missed = false
    val log = mutableListOf<Outcome>()

    val finished get() = i >= cards.size
    val card get() = cards.getOrNull(i)

    companion object {
        /** After two moves "tomorrow" is gone: do it today or drop it. */
        const val MAX_MOVES = 2
    }

    private fun canPostpone(c: Card) = c.moves < MAX_MOVES
    private fun timeOf(c: Card) = c.due.drop(11).takeIf { it.length == 5 }
    private fun on(day: String, c: Card) = day + (timeOf(c)?.let { " $it" } ?: "")
    private fun eveningLeft() = nowMin < 21 * 60

    fun options(): List<Option> {
        val c = card ?: return emptyList()
        return if (stage == Stage.WHEN) when (c.kind) {
            Kind.DID -> listOfNotNull(
                Option("tonight", "Tonight").takeIf { eveningLeft() },
                Option("tomorrow", "Tomorrow").takeIf { canPostpone(c) },
                Option("drop", "Drop it"))
            else -> listOfNotNull(
                Option("later", "2 hours later").takeIf { laterMin(c) != null },
                Option("evening", "In the evening").takeIf { (Logic.minute(timeOf(c) ?: "") ?: 0) < 19 * 60 },
                Option("drop", "Drop it"))
        } else when (c.kind) {
            Kind.DID -> listOf(Option("done", "Done"), Option("not_done", "Not done"))
            Kind.PLAN -> listOf(Option("keep", "Still good"), Option("change", "Change it"))
            Kind.ASK -> listOf(Option("type", "Type it"), Option("skip", "Skip"))
        }
    }

    private fun laterMin(c: Card) = Logic.minute(timeOf(c) ?: "")?.plus(120)?.takeIf { it <= 22 * 60 }

    /** The question shown on the card (and read out when there is no live voice). */
    fun question(): String {
        val c = card ?: return ""
        return when {
            stage == Stage.WHEN && c.kind == Kind.DID && !canPostpone(c) -> "Moved ${c.moves} times already. Do it today, or drop it?"
            stage == Stage.WHEN && c.kind == Kind.DID -> "When instead?"
            stage == Stage.WHEN -> "What should change?"
            c.kind == Kind.DID -> "Did this happen?"
            c.kind == Kind.PLAN -> "Coming up. Still good?"
            else -> c.label
        }
    }

    /** One line for the voice: exactly one thing to ask. */
    fun brief(): String {
        val c = card ?: return "All cards are finished. Say one short closing line (under 12 words), no question, then stop."
        val what = when {
            stage == Stage.WHEN && c.kind == Kind.DID && !canPostpone(c) ->
                "it didn't happen and was already moved ${c.moves} times. Ask: today, or drop it? Tomorrow is not an option"
            stage == Stage.WHEN && c.kind == Kind.DID -> "it didn't happen. Ask only: when instead?"
            stage == Stage.WHEN -> "he wants to change it. Ask only: what time or day?"
            c.kind == Kind.DID -> "due ${c.whenText}. Ask only whether it happened"
            c.kind == Kind.PLAN -> "planned for ${c.whenText}. Ask only whether that still works"
            else -> "ask him exactly this open question"
        }
        return "CARD ${i + 1} of ${cards.size}: \"${c.label}\" — $what. One short sentence, then stop and wait."
    }

    /** time: "HH:mm" or "yyyy-MM-dd HH:mm" or "yyyy-MM-dd", only for "move". */
    fun answer(key: String, time: String = "", note: String = ""): Step {
        val c = card ?: return Step(error = "The review is already finished.")
        fun end(o: Outcome): Step { log.add(o); i++; stage = Stage.FIRST; missed = false; return Step(o) }
        val late = missed || c.kind == Kind.DID
        return when (key) {
            "keep", "change" -> if (c.kind == Kind.DID) Step(error = "That doesn't answer it. Did it happen or not?")
                else if (c.kind == Kind.ASK) Step(error = "His answer is missing.")
                else if (key == "keep") end(Outcome(c, "kept")) else { stage = Stage.WHEN; Step() }
            "done" -> if (c.kind == Kind.ASK) Step(error = "His answer is missing.") else end(Outcome(c, if (c.kind == Kind.PLAN) "kept" else "done", note = note))
            "not_done" -> { if (c.kind == Kind.ASK) return end(Outcome(c, "skipped")); missed = c.kind == Kind.DID; stage = Stage.WHEN; Step() }
            "tonight" -> end(Outcome(c, "moved", today, missed = late))
            "tomorrow" -> if (!canPostpone(c)) Step(error = "Tomorrow isn't an option any more: it was already moved ${c.moves} times. Today, or drop it?")
                else end(Outcome(c, "moved", on(tomorrow, c), missed = late))
            "later" -> laterMin(c)?.let { end(Outcome(c, "moved", c.due.take(10) + " " + Logic.hm(it))) } ?: Step(error = "Two hours later is too late in the day.")
            "evening" -> end(Outcome(c, "moved", c.due.take(10) + " 19:00"))
            "drop" -> end(Outcome(c, "dropped", missed = late))
            "skip" -> end(Outcome(c, "skipped"))
            "answer" -> if (c.kind != Kind.ASK) Step(error = "This card needs a yes, no, or a new time.") else if (note.isBlank()) Step(error = "His answer is missing.") else end(Outcome(c, "answered", note = note.trim().take(300)))
            "move" -> move(c, time, late) { end(it) }
            else -> Step(error = "Unknown answer.")
        }
    }

    private fun move(c: Card, time: String, late: Boolean, end: (Outcome) -> Step): Step {
        val t = time.trim()
        val m = Regex("""^(?:(\d{4}-\d{2}-\d{2}))?\s*(?:(\d{1,2}:\d{2}))?$""").find(t)
        if (t.isBlank() || m == null) return Step(error = "No clear time. Ask him once: what day and time?")
        val hm = m.groupValues[2].takeIf { it.isNotBlank() }?.let { Logic.minute(it) ?: return Step(error = "That time doesn't exist. Ask again.") }
        val day = m.groupValues[1].ifBlank { if (c.kind == Kind.PLAN) c.due.take(10) else if (hm != null && hm <= nowMin) tomorrow else today }
        if (day < today || (day == today && hm != null && hm <= nowMin)) return Step(error = "That time has already passed. Ask him for a later one.")
        if (c.kind == Kind.DID && day > today && !canPostpone(c))
            return Step(error = "Another day isn't an option any more: it was already moved ${c.moves} times. Today, or drop it?")
        return end(Outcome(c, "moved", day + (hm?.let { " " + Logic.hm(it) } ?: ""), missed = late))
    }

    /** Back to the card before. Returns what has to be undone. */
    fun back(): Outcome? {
        if (stage == Stage.WHEN) { stage = Stage.FIRST; missed = false; return null }
        if (log.isEmpty()) return null
        i--; stage = Stage.FIRST; missed = false
        return log.removeAt(log.size - 1)
    }

    fun summary(): String {
        fun n(w: String) = log.count { it.what == w }
        val parts = listOf("done" to n("done"), "moved" to n("moved"), "dropped" to n("dropped"), "confirmed" to n("kept"), "answered" to n("answered"), "skipped" to n("skipped"))
            .filter { it.second > 0 }.joinToString(", ") { "${it.second} ${it.first}" }
        return if (parts.isBlank()) "Nothing to go over." else parts.replaceFirstChar { it.uppercase(Locale.US) } + "."
    }
}
