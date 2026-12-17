package com.alef.wakecall

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.MotionEvent
import android.view.View

/**
 * Way out of a wake-up call: hold one of the given views for 3 seconds.
 * Fed from the activity's dispatchTouchEvent, so no child view can swallow the touch, and it shows a countdown.
 */
class EscapeHatch(private val c: Context, private val targets: () -> List<View>, private val onCount: (Int) -> Unit, private val onEscape: () -> Unit) {
    private val h = Handler(Looper.getMainLooper())
    private var left = 0
    private val pad = (24 * c.resources.displayMetrics.density)

    private val step = object : Runnable {
        override fun run() {
            left--
            if (left > 0) { onCount(left); buzz(30); h.postDelayed(this, 1000) }
            else { left = 0; buzz(250); onEscape() }
        }
    }

    private fun buzz(ms: Long) = try {
        c.getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    } catch (_: Exception) { }

    private fun hit(e: MotionEvent) = targets().any { v ->
        if (!v.isShown) return@any false
        val p = IntArray(2); v.getLocationOnScreen(p)
        e.rawX >= p[0] - pad && e.rawX <= p[0] + v.width + pad && e.rawY >= p[1] - pad && e.rawY <= p[1] + v.height + pad
    }

    fun touch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (hit(e)) { h.removeCallbacks(step); left = 3; onCount(3); h.postDelayed(step, 1000) }
            // A sleepy thumb moves a bit; only leaving the area stops it.
            MotionEvent.ACTION_MOVE -> if (left > 0 && !hit(e)) cancel()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> cancel()
        }
    }

    fun cancel() {
        h.removeCallbacks(step)
        if (left > 0) { left = 0; onCount(0) }
    }
}
