package com.alef.wakecall

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Home-screen widgets: big one (now / next call / top task / call + message) and a small "call Athena". */
object Widgets {
    private const val ACTION_DONE = "com.alef.wakecall.WIDGET_DONE"

    fun refresh(c: Context) {
        try {
            val m = AppWidgetManager.getInstance(c)
            m.getAppWidgetIds(ComponentName(c, AthenaWidget::class.java)).forEach { m.updateAppWidget(it, main(c)) }
            m.getAppWidgetIds(ComponentName(c, AthenaWidgetSmall::class.java)).forEach { m.updateAppWidget(it, small(c)) }
        } catch (_: Exception) { }
    }

    private fun hm(t: Long) = SimpleDateFormat("HH:mm", Locale.US).format(Date(t))

    private fun nextCall(c: Context): Pair<Long, String>? {
        val now = System.currentTimeMillis()
        val l = mutableListOf<Pair<Long, String>>()
        if (Prefs.wakeEnabled(c) && !Calls.blocked(c, true)) {
            val t = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, Prefs.wakeHour(c)); set(Calendar.MINUTE, Prefs.wakeMin(c)); set(Calendar.SECOND, 0)
                if (timeInMillis < now) add(Calendar.DAY_OF_YEAR, 1)
            }.timeInMillis
            l.add(t to "Wake-up call")
        }
        l.addAll(Prefs.plannedCalls(c).filter { it.first > now && Calls.wanted(c, it.second) && !Calls.blocked(c, it.second.contains("wake", true)) })
        return l.minByOrNull { it.first }?.let { it.first to Logic.cleanReason(it.second) }
    }

    /** The current (or next) block from the day plan, e.g. "15:00-16:30 Film reel". */
    private fun nowLine(c: Context): String {
        val re = Regex("""^\s*(\d{1,2}):(\d{2})\s*[-–]\s*(\d{1,2}):(\d{2})\s+(.+)$""")
        val cal = Calendar.getInstance()
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val blocks = Prefs.plan(c).lines().mapNotNull { re.find(it) }.map {
            val g = it.groupValues
            Triple(g[1].toInt() * 60 + g[2].toInt(), g[3].toInt() * 60 + g[4].toInt(), "${g[1]}:${g[2]}–${g[3]}:${g[4]}  ${g[5].trim()}")
        }
        blocks.firstOrNull { nowMin in it.first until it.second }?.let { return "Now  ${it.third}" }
        blocks.firstOrNull { it.first > nowMin }?.let { return "Next  ${it.third}" }
        val (n, _) = Schedule.todaySummary(c)
        return n.replaceFirstChar { it.uppercase() }
    }

    private fun firstOpenTask(c: Context): Pair<Int, String>? = try {
        val a = JSONArray(Prefs.tasks(c))
        (0 until a.length()).map { it to a.getJSONObject(it) }.firstOrNull { it.second.optString("status") != "done" }
            ?.let { (i, t) -> i to t.optString("task") }
    } catch (_: Exception) { null }

    private fun pi(c: Context, code: Int, i: Intent) =
        PendingIntent.getActivity(c, code, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun main(c: Context): RemoteViews {
        val v = RemoteViews(c.packageName, R.layout.widget_main)
        val l = Prefs.promiseLog(c).takeLast(10)
        v.setTextViewText(R.id.w_pressure, listOf("Easy", "Normal", "Tight")[Prefs.pressure(c)] +
            if (l.isNotEmpty()) " · ${l.count { it == 'k' }}/${l.length}" else "")
        v.setTextViewText(R.id.w_now, nowLine(c))
        v.setTextViewText(R.id.w_next, nextCall(c)?.let { "☎ ${hm(it.first)}  ${it.second}" } ?: "☎ No calls planned")
        val task = firstOpenTask(c)
        if (task == null) {
            v.setTextViewText(R.id.w_task, "No open tasks")
            v.setViewVisibility(R.id.w_done, View.GONE)
        } else {
            v.setTextViewText(R.id.w_task, "○ ${task.second}")
            v.setViewVisibility(R.id.w_done, View.VISIBLE)
            v.setOnClickPendingIntent(R.id.w_done, PendingIntent.getBroadcast(c, 31,
                Intent(c, AthenaWidget::class.java).setAction(ACTION_DONE).putExtra("i", task.first).putExtra("t", task.second),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        v.setOnClickPendingIntent(R.id.w_call, pi(c, 32, Intent(c, MainActivity::class.java).putExtra("action", "call")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)))
        v.setOnClickPendingIntent(R.id.w_msg, pi(c, 33, Intent(c, ManagerChatActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
        v.setOnClickPendingIntent(R.id.w_now, pi(c, 34, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
        return v
    }

    private fun small(c: Context): RemoteViews {
        val v = RemoteViews(c.packageName, R.layout.widget_small)
        v.setTextViewText(R.id.ws_next, nextCall(c)?.let { "Next ☎ ${hm(it.first)}" } ?: "No calls planned")
        v.setOnClickPendingIntent(R.id.ws_root, pi(c, 35, Intent(c, MainActivity::class.java).putExtra("action", "call")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)))
        return v
    }

    /** ✓ on the widget: finish that task (only if it's still the same one). */
    fun done(c: Context, i: Int, label: String) {
        try {
            val a = JSONArray(Prefs.tasks(c))
            if (i < a.length() && a.getJSONObject(i).optString("task") == label) {
                a.getJSONObject(i).put("status", "done")
                Prefs.setTasks(c, a.toString())
                NotionSync.syncAsync(c)
            }
        } catch (_: Exception) { }
        refresh(c)
    }

    fun isDone(action: String?) = action == ACTION_DONE
}

class AthenaWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) = Widgets.refresh(c)
    override fun onReceive(c: Context, i: Intent) {
        if (Widgets.isDone(i.action)) Widgets.done(c, i.getIntExtra("i", -1), i.getStringExtra("t") ?: "")
        else super.onReceive(c, i)
    }
}

class AthenaWidgetSmall : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) = Widgets.refresh(c)
}
