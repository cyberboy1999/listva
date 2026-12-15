package dev.listva

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Build
import android.view.View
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

class WidgetRefreshTest {
    @Test fun databaseChangesAndChecklistActionsRefreshHostedWidgets() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("bindWidgetFixture") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && app.packageName == "dev.listva.debug")
        check(!app.getSharedPreferences("lock", 0).contains("pin"))
        val dao = db(app).dao()
        val manager = AppWidgetManager.getInstance(app)
        val host = withContext(Dispatchers.Main) { AppWidgetHost(app, 8736) }
        val note = Note(title = "Widget first title", body = "- [ ] Synthetic task", pinned = true)
        val ids = mutableListOf<Int>()

        suspend fun bind(provider: Class<out ListvaWidget>): AppWidgetHostView = withContext(Dispatchers.Main) {
            val id = host.allocateAppWidgetId()
            ids += id
            check(manager.bindAppWidgetIdIfAllowed(id, ComponentName(app, provider))) {
                "Grant AppWidget bind permission to the debug app on this isolated emulator"
            }
            host.createView(app, id, checkNotNull(manager.getAppWidgetInfo(id)))
        }

        suspend fun awaitText(view: AppWidgetHostView, id: Int, expected: String) {
            withTimeout(20000) {
                while (withContext(Dispatchers.Main) {
                    view.findViewById<TextView>(id)?.text?.toString() != expected
                }) delay(100)
            }
        }

        try {
            dao.put(note)
            val pinned = bind(PinnedWidget::class.java)
            val checklist = bind(ChecklistWidget::class.java)
            withContext(Dispatchers.Main) { host.startListening() }
            awaitText(pinned, R.id.widget_item, note.title)
            awaitText(checklist, R.id.widget_action, "☐")

            val edited = note.copy(title = "Widget changed title", modified = System.currentTimeMillis())
            dao.put(edited)
            awaitText(pinned, R.id.widget_item, edited.title)
            awaitText(checklist, R.id.widget_item, edited.title + " · 1")

            withContext(Dispatchers.Main) {
                check(checklist.findViewById<View>(R.id.widget_action).performClick())
            }
            awaitText(checklist, R.id.widget_action, "☑")
            assertEquals("- [x] Synthetic task", dao.get(note.id)?.body)

            dao.put(checkNotNull(dao.get(note.id)).copy(status = 1))
            awaitText(pinned, R.id.widget_item, tr("Нет записей", "No entries"))
            awaitText(checklist, R.id.widget_item, tr("Нет записей", "No entries"))
        } finally {
            withContext(Dispatchers.Main) {
                host.stopListening()
                ids.forEach(host::deleteAppWidgetId)
            }
            dao.remove(note.id)
        }
    }
}
