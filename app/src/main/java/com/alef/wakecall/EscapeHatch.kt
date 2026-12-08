package com.alef.wakecall

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View

/** Hidden way out of a wake-up call: press and hold the view for [ms]. */
object EscapeHatch {
    @SuppressLint("ClickableViewAccessibility")
    fun attach(v: View, ms: Long = 3000, onEscape: () -> Unit) {
        val h = Handler(Looper.getMainLooper())
        val fire = Runnable { onEscape() }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> h.postDelayed(fire, ms)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> h.removeCallbacks(fire)
            }
            true
        }
    }
}
