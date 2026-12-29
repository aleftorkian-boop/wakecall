package com.alef.wakecall

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/** Athena's face. She looks at him while talking or listening and down at the card when he answers. */
class OwlView(c: Context) : View(c) {
    enum class Mood { LISTENING, SPEAKING, CARD, ASLEEP }

    var mood = Mood.LISTENING
        set(v) { if (field != v) { field = v; invalidate() } }

    private val lilac = Color.parseColor("#9B8CFF"); private val gold = Color.parseColor("#E8C07A")
    private val dark = Color.parseColor("#0C0D16"); private val face = Color.parseColor("#1F2035")
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 13f; color = lilac; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    private val head = Path().apply { moveTo(84f, 168f); cubicTo(40f, 216f, 34f, 286f, 92f, 366f); lineTo(190f, 420f); lineTo(256f, 450f); lineTo(322f, 420f); lineTo(420f, 366f); cubicTo(478f, 286f, 472f, 216f, 428f, 168f) }
    private val dome = Path().apply { moveTo(132f, 100f); cubicTo(196f, 56f, 316f, 56f, 380f, 100f) }
    private val brow = Path().apply {
        moveTo(38f, 62f); cubicTo(70f, 98f, 130f, 92f, 180f, 118f); cubicTo(220f, 138f, 244f, 162f, 256f, 190f)
        cubicTo(268f, 162f, 292f, 138f, 332f, 118f); cubicTo(382f, 92f, 442f, 98f, 474f, 62f); cubicTo(474f, 118f, 456f, 150f, 428f, 168f)
        cubicTo(386f, 148f, 318f, 170f, 274f, 246f); lineTo(256f, 264f); lineTo(238f, 246f); cubicTo(194f, 170f, 126f, 148f, 84f, 168f)
        cubicTo(56f, 150f, 38f, 118f, 38f, 62f); close()
    }
    private val beak = Path()
    private var gaze = 0f; private var open = 0f; private var lid = 0f
    private val reduce = android.provider.Settings.Global.getFloat(c.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    init { contentDescription = "Athena" }

    override fun onDraw(cv: Canvas) {
        val t = System.currentTimeMillis()
        val s = min(width / 464f, height / 416f)
        cv.save(); cv.translate((width - 464f * s) / 2f, (height - 416f * s) / 2f); cv.scale(s, s); cv.translate(-24f, -48f)
        // Ease towards the target pose.
        gaze += ((if (mood == Mood.CARD) 22f else 0f) - gaze) * 0.25f
        val talk = if (mood == Mood.SPEAKING) (if (reduce) 0.6f else abs(sin(t / 95.0) * sin(t / 210.0)).toFloat()) else 0f
        open += (talk - open) * 0.45f
        val blink = !reduce && t % 4300 < 150
        lid += ((if (mood == Mood.ASLEEP || blink) 1f else 0f) - lid) * 0.55f

        fill.color = face; cv.drawPath(head, fill); cv.drawPath(head, line); cv.drawPath(dome, line)
        for (x in floatArrayOf(162f, 350f)) {
            fill.color = dark; cv.drawCircle(x, 252f, 72f, fill)
            cv.save(); cv.translate(0f, gaze); cv.scale(1f, 1f - 0.92f * lid, x, 258f)
            fill.color = if (mood == Mood.SPEAKING) lilac else gold; cv.drawCircle(x, 258f, 40f, fill)
            fill.color = dark; cv.drawCircle(x, 258f, 19f, fill)
            fill.color = Color.WHITE; cv.drawCircle(x + 10f, 246f, 7f, fill)
            cv.restore()
            cv.drawCircle(x, 252f, 72f, line)
        }
        fill.color = face; cv.drawPath(brow, fill); cv.drawPath(brow, line)
        beak.reset(); beak.moveTo(256f, 264f); beak.lineTo(286f + 8f * open, 298f); beak.lineTo(256f, 362f + 26f * open); beak.lineTo(226f - 8f * open, 298f); beak.close()
        fill.color = dark; cv.drawPath(beak, fill); cv.drawPath(beak, line)
        cv.restore()
        if (isAttachedToWindow && !reduce) postInvalidateOnAnimation()
        else if (abs(gaze - (if (mood == Mood.CARD) 22f else 0f)) > 0.5f || abs(open - talk) > 0.05f) postInvalidateOnAnimation()
    }
}
