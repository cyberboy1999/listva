package dev.listva

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SaveRetryTest {
    @Test fun retryAfterClosingEditorWritesFailedNote() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val database = db(app)
        val note = Note(title = "Save retry fixture")
        val trigger = "test_save_retry"
        val writer = database.openHelper.writableDatabase
        writer.execSQL(
            "CREATE TRIGGER $trigger BEFORE INSERT ON Note " +
                "WHEN NEW.id = '${note.id}' BEGIN SELECT RAISE(FAIL, 'test write failure'); END"
        )
        val model = withContext(Dispatchers.Main) { Library(app) }
        try {
            withContext(Dispatchers.Main) {
                model.open(note, save = true)
                model.close()
            }
            withTimeout(10000) {
                while (!withContext(Dispatchers.Main) { model.error }) delay(50)
            }
            assertNull(model.draft)
            assertNull(database.dao().get(note.id))
            writer.execSQL("DROP TRIGGER $trigger")
            withContext(Dispatchers.Main) { model.retrySave() }
            withTimeout(10000) {
                while (database.dao().get(note.id) == null) delay(50)
            }
            assertEquals(note, database.dao().get(note.id))
        } finally {
            writer.execSQL("DROP TRIGGER IF EXISTS $trigger")
            database.dao().remove(note.id)
        }
    }
}
