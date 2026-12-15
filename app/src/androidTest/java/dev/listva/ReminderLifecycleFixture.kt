package dev.listva

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** The host verifies delivery without starting the app after the system transition. */
class ReminderLifecycleFixture {
    @Test fun stage() = runBlocking {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && app.packageName == "dev.listva.debug")
        val arguments = InstrumentationRegistry.getArguments()
        val phase = arguments.getString("reminderPhase") ?: return@runBlocking
        val id = arguments.getString("reminderId")!!
        require(id.matches(Regex("lifecycle-[a-z]+-[0-9]+")))
        val dao = db(app).dao()
        when (phase) {
            "stage" -> {
                instrument.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
                check(app.getSystemService(AlarmManager::class.java)!!.canScheduleExactAlarms())
                val seconds = arguments.getString("reminderSeconds")!!.toLong()
                require(seconds in 10..120)
                val note = Note(id = id, title = "Synthetic lifecycle check", due = System.currentTimeMillis() + seconds * 1000)
                dao.put(note)
                schedule(app, note)
                android.util.Log.i("ListvaTest", "staged $id due=" + note.due)
            }
            "clean" -> {
                val note = dao.get(id) ?: return@runBlocking
                dao.remove(id)
                schedule(app, note.copy(done = true))
                app.getSharedPreferences("alarm_delivery", Context.MODE_PRIVATE)
                    .edit().remove(id).remove("sent:$id").commit()
                Unit
            }
            else -> error("Unknown fixture phase")
        }
    }
}
