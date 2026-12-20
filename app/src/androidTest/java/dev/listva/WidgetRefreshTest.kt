package dev.listva

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.text.DateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date

class WidgetRefreshTest {
    @Test fun databaseChangesAndChecklistActionsRefreshHostedWidgets() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bindWidgetFixture") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && app.packageName == "dev.listva.debug")
        check(!app.getSharedPreferences("lock", 0).contains("pin"))
        val dao = db(app).dao()
        val manager = AppWidgetManager.getInstance(app)
        val host = withContext(Dispatchers.Main) { AppWidgetHost(app, 8736) }
        val today = LocalDate.now()
        val zone = ZoneId.systemDefault()
        val due = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val note = Note(title = "Widget first title", body = "  - [ ] Synthetic task", pinned = true, due = due)
        val extra = Note(title = "Widget second title")
        val prose = Note(title = "Widget prose", body = "Literal - [ ] example", pinned = true, modified = note.modified + 60000)
        val ids = mutableListOf<Int>()
        val ui = app.getSharedPreferences("ui", 0)
        val themeBefore = ui.getInt("theme", 0)
        val hadTheme = ui.contains("theme")

        suspend fun bind(provider: Class<out ListvaWidget>): AppWidgetHostView = withContext(Dispatchers.Main) {
            val id = host.allocateAppWidgetId()
            ids += id
            check(manager.bindAppWidgetIdIfAllowed(id, ComponentName(app, provider))) {
                "Grant AppWidget bind permission to the debug app on this isolated emulator"
            }
            host.createView(app, id, checkNotNull(manager.getAppWidgetInfo(id)))
        }

        suspend fun awaitUpdate(updated: () -> Boolean) {
            withTimeout(20000) {
                while (!withContext(Dispatchers.Main) { updated() }) delay(100)
            }
        }

        suspend fun awaitText(view: AppWidgetHostView, id: Int, expected: String) =
            awaitUpdate { view.findViewById<TextView>(id)?.text?.toString() == expected }

        fun resize(view: AppWidgetHostView, height: Int) {
            manager.updateAppWidgetOptions(view.appWidgetId, Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
            })
        }

        try {
            dao.put(note)
            val quick = bind(QuickWidget::class.java)
            val pinned = bind(PinnedWidget::class.java)
            val latest = bind(LatestWidget::class.java)
            val upcoming = bind(UpcomingWidget::class.java)
            val todayWidget = bind(TodayWidget::class.java)
            val checklist = bind(ChecklistWidget::class.java)
            val date = Date(due)
            val dayTime = DateFormat.getTimeInstance(DateFormat.SHORT).format(date)
            val calendarTime = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(date)
            withContext(Dispatchers.Main) { host.startListening() }
            awaitText(quick, R.id.widget_heading, "＋  " + app.getString(R.string.widget_quick))
            awaitText(pinned, R.id.widget_item, note.title)
            awaitText(latest, R.id.widget_item, note.title)
            awaitText(upcoming, R.id.widget_item, "$calendarTime  ${note.title}")
            awaitText(todayWidget, R.id.widget_item, "$dayTime  ${note.title}")
            awaitText(checklist, R.id.widget_action, "☐")

            dao.put(extra)
            resize(latest, 240)
            awaitUpdate { latest.findViewById<ViewGroup>(R.id.widget_rows)?.childCount == 2 }
            resize(latest, 96)
            awaitUpdate { latest.findViewById<ViewGroup>(R.id.widget_rows)?.childCount == 1 }
            dao.remove(extra.id)

            val widgetViews = listOf(quick, pinned, latest, upcoming, todayWidget, checklist)
            for ((theme, color) in listOf(1 to 0xFFFFF8F1.toInt(), 2 to 0xFF211F1D.toInt(), 3 to Color.BLACK)) {
                check(ui.edit().putInt("theme", theme).commit())
                refreshWidgets(app)
                awaitUpdate {
                    widgetViews.all { (it.findViewById<View>(android.R.id.background)?.background as? ColorDrawable)?.color == color }
                }
            }

            val edited = note.copy(title = "Widget changed title", modified = System.currentTimeMillis())
            dao.put(edited)
            awaitText(pinned, R.id.widget_item, edited.title)
            awaitText(latest, R.id.widget_item, edited.title)
            awaitText(upcoming, R.id.widget_item, "$calendarTime  ${edited.title}")
            awaitText(todayWidget, R.id.widget_item, "$dayTime  ${edited.title}")
            awaitText(checklist, R.id.widget_item, edited.title + " · 1")

            dao.put(prose)
            awaitText(pinned, R.id.widget_item, prose.title)
            awaitText(checklist, R.id.widget_item, edited.title + " · 1")
            withContext(Dispatchers.Main) {
                check(checklist.findViewById<View>(R.id.widget_action).performClick())
            }
            awaitText(checklist, R.id.widget_action, "☑")
            assertEquals("  - [x] Synthetic task", dao.get(note.id)?.body)

            dao.remove(prose.id)
            dao.put(checkNotNull(dao.get(note.id)).copy(status = 1))
            for (widget in listOf(pinned, latest, upcoming, todayWidget, checklist)) {
                awaitText(widget, R.id.widget_item, tr("Нет записей", "No entries"))
            }
        } finally {
            withContext(Dispatchers.Main) {
                host.stopListening()
                ids.forEach(host::deleteAppWidgetId)
            }
            val restoreTheme = ui.edit()
            if (hadTheme) restoreTheme.putInt("theme", themeBefore) else restoreTheme.remove("theme")
            check(restoreTheme.commit())
            dao.remove(note.id)
            dao.remove(extra.id)
            dao.remove(prose.id)
        }
    }
}
