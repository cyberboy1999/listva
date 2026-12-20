package dev.listva

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.DateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date

class QuickWidget : ListvaWidget()
class PinnedWidget : ListvaWidget()
class LatestWidget : ListvaWidget()
class UpcomingWidget : ListvaWidget()
class TodayWidget : ListvaWidget()
class ChecklistWidget : ListvaWidget()

private val providers = mapOf(
    QuickWidget::class.java to R.string.widget_quick, PinnedWidget::class.java to R.string.widget_pinned,
    LatestWidget::class.java to R.string.widget_latest, UpcomingWidget::class.java to R.string.widget_upcoming,
    TodayWidget::class.java to R.string.widget_today, ChecklistWidget::class.java to R.string.widget_checklist
)
private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val widgetLock = Mutex()
private const val TOGGLE = "dev.listva.CHECK"
private fun Context.privateMode() = getSharedPreferences("lock", 0).contains("pin")

private suspend fun toggle(context: Context, intent: Intent) {
    val index = intent.getIntExtra("line", -1)
    val db = db(context)
    db.withTransaction {
        if (context.privateMode()) return@withTransaction
        val note = db.dao().get(intent.getStringExtra("id") ?: return@withTransaction) ?: return@withTransaction
        if (note.modified != intent.getLongExtra("modified", -1) || note.status != 0) return@withTransaction
        val lines = note.body.lines().toMutableList()
        val line = lines.getOrNull(index) ?: return@withTransaction
        val mark = checklistLine.matchEntire(line)?.groups?.get(2) ?: return@withTransaction
        lines[index] = line.replaceRange(mark.range, if (mark.value == "x") " " else "x")
        db.dao().put(note.copy(body = lines.joinToString("\n"), modified = System.currentTimeMillis()))
    }
}

open class ListvaWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        widgetScope.launch {
            try {
                if (intent.action == TOGGLE) toggle(context, intent)
                drawWidgets(context.applicationContext)
            } catch (_: Exception) {
                // Storage may still be locked during a boot broadcast.
            } finally { pending.finish() }
        }
    }
}

fun refreshWidgets(context: Context) {
    val app = context.applicationContext
    widgetScope.launch { runCatching { drawWidgets(app) } }
}

private data class Entry(val note: Note, val label: String, val line: Int = -1, val checked: Boolean = false)

private suspend fun entries(context: Context, kind: Class<out ListvaWidget>, limit: Int): List<Entry> {
    if (kind == QuickWidget::class.java || context.privateMode()) return emptyList()
    val today = LocalDate.now()
    val zone = ZoneId.systemDefault()
    val start = today.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val clause = when (kind) {
        PinnedWidget::class.java -> "AND pinned=1 ORDER BY modified DESC LIMIT 1"
        UpcomingWidget::class.java -> "AND due>0 AND done=0 ORDER BY due LIMIT $limit"
        TodayWidget::class.java -> "AND due>=$start AND due<$end AND done=0 ORDER BY due LIMIT $limit"
        ChecklistWidget::class.java -> "AND (body LIKE '%- [ ] %' OR body LIKE '%- [x] %') ORDER BY pinned DESC, modified DESC"
        else -> "ORDER BY pinned DESC, modified DESC LIMIT $limit"
    }
    val store = db(context)
    val ids = store.openHelper.readableDatabase.query("SELECT id FROM Note WHERE status=0 $clause").use {
        buildList { while (it.moveToNext()) add(it.getString(0)) }
    }
    val rows = mutableListOf<Entry>()
    for (id in ids) {
        val note = store.dao().get(id) ?: continue
        val title = note.title.take(100).ifBlank { tr("Без названия", "Untitled") }
        when (kind) {
            ChecklistWidget::class.java -> {
                var count = 0
                for ((i, line) in note.body.lineSequence().withIndex()) {
                    val item = checklistLine.matchEntire(line) ?: continue
                    count++
                    rows.add(Entry(note, "$title · $count", i, item.groupValues[2] == "x"))
                    if (rows.size >= limit) break
                }
                if (rows.isNotEmpty()) return rows
            }
            TodayWidget::class.java, UpcomingWidget::class.java -> {
                val format = if (kind == TodayWidget::class.java) DateFormat.getTimeInstance(DateFormat.SHORT)
                    else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                rows.add(Entry(note, format.format(Date(note.due)) + "  " + title))
            }
            else -> rows.add(Entry(note, title))
        }
    }
    return rows
}

private suspend fun drawWidgets(context: Context) = widgetLock.withLock {
    val manager = AppWidgetManager.getInstance(context)
    val theme = context.getSharedPreferences("ui", 0).getInt("theme", 0)
    val dark = theme >= 2 || (theme == 0 &&
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
    val bg = when { theme == 3 -> Color.BLACK; dark -> 0xFF211F1D.toInt(); else -> 0xFFFFF8F1.toInt() }
    val tint = if (dark) 0xFFFFB377.toInt() else 0xFFA54810.toInt()
    val ink = if (dark) 0xFFF7F3ED.toInt() else 0xFF251F1A.toInt()
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    fun open(id: String? = null, create: Boolean = false): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .setIdentifier(id ?: if (create) "new" else "home")
            .putExtra("new", create)
        if (id != null) intent.putExtra("id", id)
        return PendingIntent.getActivity(context, 0, intent, flags)
    }
    for ((kind, title) in providers) {
        val widgets = manager.getAppWidgetIds(ComponentName(context, kind))
        if (widgets.isEmpty()) continue
        for (widget in widgets) {
            val options = manager.getAppWidgetOptions(widget)
            val limit = ((options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 144) - 48) / 48).coerceIn(1, 10)
            val view = RemoteViews(context.packageName, R.layout.widget_panel)
            view.setInt(android.R.id.background, "setBackgroundColor", bg)
            view.setTextColor(R.id.widget_heading, tint)
            view.removeAllViews(R.id.widget_rows)
            val quick = kind == QuickWidget::class.java
            val rows = entries(context, kind, limit)
            val heading = if (quick) "＋  " + context.getString(title) else context.getString(title)
            view.setTextViewText(R.id.widget_heading, heading)
            view.setOnClickPendingIntent(R.id.widget_heading, open(create = quick))
            if (!quick && (rows.isEmpty() || context.privateMode())) {
                val item = RemoteViews(context.packageName, R.layout.widget_item)
                item.setTextColor(R.id.widget_item, ink)
                item.setTextViewText(R.id.widget_item, if (context.privateMode()) tr("Открыть Листву", "Open Listva")
                    else tr("Нет записей", "No entries"))
                item.setOnClickPendingIntent(R.id.widget_item, open())
                view.addView(R.id.widget_rows, item)
            } else for (entry in rows) {
                val item = RemoteViews(context.packageName, R.layout.widget_item)
                item.setTextColor(R.id.widget_item, ink)
                item.setTextViewText(R.id.widget_item, entry.label)
                item.setOnClickPendingIntent(R.id.widget_item, open(entry.note.id))
                if (entry.line >= 0) {
                    val intent = Intent(context, ChecklistWidget::class.java).setAction(TOGGLE)
                        .setIdentifier("${entry.note.id}/${entry.line}/${entry.note.modified}")
                        .putExtra("id", entry.note.id).putExtra("line", entry.line)
                        .putExtra("modified", entry.note.modified)
                    item.setViewVisibility(R.id.widget_action, View.VISIBLE)
                    item.setTextColor(R.id.widget_action, tint)
                    item.setTextViewText(R.id.widget_action, if (entry.checked) "☑" else "☐")
                    item.setContentDescription(R.id.widget_action, if (entry.checked) tr("Снять отметку", "Uncheck")
                        else tr("Отметить", "Check"))
                    item.setOnClickPendingIntent(R.id.widget_action, PendingIntent.getBroadcast(context, widget, intent, flags))
                }
                view.addView(R.id.widget_rows, item)
            }
            manager.updateAppWidget(widget, view)
        }
    }
}
