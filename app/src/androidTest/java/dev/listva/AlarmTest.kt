package dev.listva

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Disposable Android SDK emulator only. Never grant permissions on a physical phone. */
class AlarmTest {
    private suspend fun awaitCondition(predicate: suspend () -> Boolean) {
        withTimeout(30000) {
            while (!predicate()) delay(100)
        }
    }

    @Test fun deliverySnoozeAndComplete() = runBlocking {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.MODEL.contains("sdk", ignoreCase = true)) {
            "AlarmTest must run on an Android SDK emulator"
        }
        check(app.packageName == "dev.listva.debug")
        instrument.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)!!
        awaitCondition { manager.areNotificationsEnabled() }
        val id = UUID.randomUUID().toString()
        val dao = db(app).dao()
        val delivery = app.getSharedPreferences("alarm_delivery", Context.MODE_PRIVATE)
        val exact = app.getSystemService(AlarmManager::class.java)!!.canScheduleExactAlarms()
        val note = Note(id = id, title = "Private title $id", body = "Secret text $id",
            due = System.currentTimeMillis() + if (exact) 6000L else -1000L)
        fun active() = manager.activeNotifications.filter { it.tag == id && it.id == 1 }
        fun wake() {
            app.sendBroadcast(Intent(app, AlarmReceiver::class.java).setAction(ACTION_WAKE))
        }
        try {
            dao.put(note)
            // With exact access exercise the actual AlarmManager timer. Otherwise inject only
            // the wake broadcast for a missed reminder; the receiver and notifications are real.
            if (exact) schedule(app, note) else wake()
            android.util.Log.i("ListvaTest", "AlarmTest exactTimer=$exact")
            awaitCondition { active().size == 1 && delivery.getLong(id, 0) == note.due }
            val first = active().single()
            assertTrue(first.postTime >= note.due)
            val notification = first.notification
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertFalse(notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains(id))
            assertFalse(notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains(id))
            assertNotNull(notification.contentIntent)
            assertEquals(3, notification.actions.size)
            val snooze = requireNotNull(notification.actions[1].actionIntent)
            assertTrue(notification.actions.all { it.isAuthenticationRequired })
            val start = System.currentTimeMillis()
            snooze.send()
            awaitCondition { active().isEmpty() && (dao.get(id)?.due ?: 0) > start }
            val postponed = requireNotNull(dao.get(id))
            assertFalse(postponed.done)
            assertTrue(postponed.due in (start + 600000L)..(System.currentTimeMillis() + 600000L))
            // Bring the same reminder due again without changing system time.
            val again = postponed.copy(due = System.currentTimeMillis() - 1)
            dao.put(again)
            wake()
            awaitCondition { active().size == 1 && delivery.getLong(id, 0) == again.due }
            val second = active().single()
            // An action kept from an old occurrence must not act on the replacement.
            snooze.send()
            requireNotNull(second.notification.actions[0].actionIntent).send()
            awaitCondition { dao.get(id)?.done == true && active().isEmpty() && !delivery.contains(id) }
            assertEquals(again.due, requireNotNull(dao.get(id)).due)
            assertFalse(delivery.contains(id))
        } finally {
            dao.remove(id)
            manager.cancel(id, 1)
            delivery.edit().remove(id).remove("sent:$id").commit()
            restoreAlarms(app)
        }
    }
}
