package com.alef.wakecall

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Shared look for the quick sheet, the review and the offline alarm. */
object Ui {
    val BG = Color.parseColor("#0C0D16"); val PANEL = Color.parseColor("#161728"); val LINE = Color.parseColor("#25263B")
    val FG = Color.parseColor("#F1F0F8"); val SUB = Color.parseColor("#9C9BB5"); val GOLD = Color.parseColor("#E8C07A")
    val LILAC = Color.parseColor("#B9B2F5"); val ACCENT = Color.parseColor("#9B8CFF"); val EDGE = Color.parseColor("#34355A")
    val SAND = Color.parseColor("#CDBB8E"); val DEEP = Color.parseColor("#1F1D3A")

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    fun rounded(c: Context, color: Int, r: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(c, r).toFloat(); if (stroke != null) setStroke(dp(c, 1), stroke)
    }

    fun night() = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Color.parseColor("#241D55"), Color.parseColor("#13122E"), BG))

    fun text(c: Context, s: CharSequence, size: Float, color: Int, bold: Boolean = false) = TextView(c).apply {
        text = s; textSize = size; setTextColor(color); setLineSpacing(0f, 1.12f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    fun ripple(back: GradientDrawable) = RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), back, null)

    /** A full-width or grid button. fill = null: outlined. */
    fun pill(c: Context, label: String, fill: Int?, textColor: Int, size: Float = 17f, onClick: () -> Unit) = TextView(c).apply {
        text = label; textSize = size; setTextColor(textColor); gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        minHeight = dp(c, 48); setPadding(dp(c, 14), dp(c, 8), dp(c, 14), dp(c, 8))
        background = ripple(if (fill != null) rounded(c, fill, 20) else rounded(c, Color.TRANSPARENT, 20, EDGE))
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
    }

    fun gap(p: LinearLayout, h: Int) = p.addView(View(p.context), LinearLayout.LayoutParams(1, dp(p.context, h)))

    /** A panel that slides up from the bottom; a tap above it closes the screen. */
    fun sheet(a: Activity, heightFraction: Float? = null): LinearLayout {
        a.window.statusBarColor = Color.TRANSPARENT; a.window.navigationBarColor = PANEL
        val panel = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(PANEL); setStroke(dp(a, 1), Color.parseColor("#3A3568"))
                val r = dp(a, 28).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(dp(a, 20), dp(a, 12), dp(a, 20), dp(a, 16))
            isClickable = true // taps on the panel don't close it
            addView(View(a).apply { background = rounded(a, Color.parseColor("#4A4966"), 2) },
                LinearLayout.LayoutParams(dp(a, 36), dp(a, 4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(a, 14) })
        }
        val h = if (heightFraction == null) FrameLayout.LayoutParams.WRAP_CONTENT else (a.resources.displayMetrics.heightPixels * heightFraction).toInt()
        a.setContentView(FrameLayout(a).apply {
            setBackgroundColor(0x99000000.toInt())
            setOnClickListener { a.finish() }
            addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h, Gravity.BOTTOM))
        })
        panel.translationY = dp(a, 420).toFloat()
        panel.animate().translationY(0f).setDuration(240L).setInterpolator(android.view.animation.DecelerateInterpolator(1.8f)).start()
        return panel
    }
}
