package dev.listva

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** Disposable Android SDK emulator only. Never grant permissions on a physical phone. */
class AlarmTest {
    private suspend fun awaitCondition(timeoutMillis: Long = 30_000, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMillis) {
            while (!predicate()) delay(100)
        }
    }

    @Test fun deniedExactAccessKeepsNotesAndGrantRestoresReminders() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("exactAccessFixture") == "true")
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && app.packageName == "dev.listva.debug")
        val clock = app.getSystemService(AlarmManager::class.java)
        check(!clock.canScheduleExactAlarms()) { "Requires an AVD without exact alarm access" }
        instrument.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        val dao = db(app).dao()
        val note = Note(title = "Exact access fixture", due = System.currentTimeMillis() - 1_000L)
        val ordinary = Note(title = "Ordinary note without exact access")
        val wakeIntent = Intent(app, AlarmReceiver::class.java).setAction(ACTION_WAKE)
        val delivery = app.getSharedPreferences("alarm_delivery", Context.MODE_PRIVATE)
        fun active() = manager.activeNotifications.singleOrNull { it.tag == note.id }
        try {
            dao.put(note)
            val model = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                Library(app.applicationContext as android.app.Application)
            }
            model.store(ordinary)
            schedule(app, note)
            app.sendBroadcast(wakeIntent)
            delay(1_000)
            assertNull(active())
            assertEquals(note, dao.get(note.id))
            awaitCondition { dao.get(ordinary.id) == ordinary }
            val future = note.copy(due = System.currentTimeMillis() + 8_000L)
            dao.put(future)
            schedule(app, future)
            val grant = instrument.uiAutomation.executeShellCommand(
                "cmd appops set --uid ${app.packageName} SCHEDULE_EXACT_ALARM allow")
            android.os.ParcelFileDescriptor.AutoCloseInputStream(grant).use { it.readBytes() }
            awaitCondition { clock.canScheduleExactAlarms() }
            awaitCondition { active() != null && delivery.getLong(note.id, 0) == future.due }
            assertTrue(requireNotNull(active()).postTime >= future.due)
        } finally {
            dao.remove(note.id)
            dao.remove(ordinary.id)
            manager.cancel(note.id, 1)
            delivery.edit().remove(note.id).remove("sent:${note.id}").commit()
            restoreAlarms(app)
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
        val note = Note(id = id, title = "Private title $id", body = "Secret text $id",
            due = System.currentTimeMillis() - 1000L)
        fun active() = manager.activeNotifications.filter { it.tag == id && it.id == 1 }
        fun wake() {
            app.sendBroadcast(Intent(app, AlarmReceiver::class.java).setAction(ACTION_WAKE))
        }
        try {
            dao.put(note)
            // The host-side ReminderLifecycleFixture suite exercises the real exact timer.
            wake()
            awaitCondition { active().size == 1 && delivery.getLong(id, 0) == note.due }
            val first = active().single()
            assertTrue(first.postTime >= note.due)
            val notification = first.notification
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals(note.title, notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
            assertFalse(text.contains(id))
            assertFalse(text.contains("Secret text"))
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

    @Test fun pinHidesTitleAndActions() = runBlocking {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.MODEL.contains("sdk", ignoreCase = true)) {
            "AlarmTest must run on an Android SDK emulator"
        }
        check(app.packageName == "dev.listva.debug")
        instrument.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)!!
        awaitCondition { manager.areNotificationsEnabled() }
        val lock = app.getSharedPreferences("lock", Context.MODE_PRIVATE)
        check(!lock.contains("pin"))
        val id = UUID.randomUUID().toString()
        val dao = db(app).dao()
        val delivery = app.getSharedPreferences("alarm_delivery", Context.MODE_PRIVATE)
        val note = Note(id = id, title = "Private title $id", body = "Secret text $id",
            due = System.currentTimeMillis() - 1000L)
        fun active() = manager.activeNotifications.filter { it.tag == id && it.id == 1 }
        try {
            check(lock.edit().putString("pin", "synthetic").commit())
            dao.put(note)
            app.sendBroadcast(Intent(app, AlarmReceiver::class.java).setAction(ACTION_WAKE))
            awaitCondition { active().size == 1 && delivery.getLong(id, 0) == note.due }
            val notification = active().single().notification
            val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
            val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals(tr("Напоминание", "Reminder"), title)
            assertFalse(title.contains("Private title"))
            assertFalse(text.contains(id))
            assertFalse(text.contains("Secret text"))
            assertTrue(notification.actions.isNullOrEmpty())
        } finally {
            lock.edit().remove("pin").commit()
            dao.remove(id)
            manager.cancel(id, 1)
            delivery.edit().remove(id).remove("sent:$id").commit()
            restoreAlarms(app)
        }
    }

    @Test fun blankTitleFallsBackToLocalizedReminder() = runBlocking {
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
        val note = Note(id = id, title = "   ", body = "Secret text $id",
            due = System.currentTimeMillis() - 1000L)
        fun active() = manager.activeNotifications.filter { it.tag == id && it.id == 1 }
        try {
            dao.put(note)
            app.sendBroadcast(Intent(app, AlarmReceiver::class.java).setAction(ACTION_WAKE))
            awaitCondition { active().size == 1 && delivery.getLong(id, 0) == note.due }
            val notification = active().single().notification
            val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
            val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals(tr("Напоминание", "Reminder"), title)
            assertFalse(text.contains(id))
            assertFalse(text.contains("Secret text"))
            assertEquals(3, notification.actions.size)
        } finally {
            dao.remove(id)
            manager.cancel(id, 1)
            delivery.edit().remove(id).remove("sent:$id").commit()
            restoreAlarms(app)
        }
    }
}
