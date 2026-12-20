package dev.listva

import android.content.Context
import android.os.Build
import android.view.WindowManager
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.*
import org.junit.Rule as JunitRule
import org.junit.Test
import java.security.KeyStore
import java.security.SecureRandom

@OptIn(ExperimentalTestApi::class)
class PinTest {
    // Queue recomposition after PIN I/O so the test clock applies dialog changes on the UI thread.
    @get:JunitRule val ui = createAndroidComposeRule<MainActivity>(effectContext = StandardTestDispatcher())
    private fun text(ru: String, en: String) = ui.onNodeWithText(tr(ru, en))

    private fun awaitLabel(ru: String, en: String, exists: Boolean = true) {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText(tr(ru, en)).fetchSemanticsNodes().isNotEmpty() == exists
        }
    }

    private fun assertSecure(expected: Boolean) {
        ui.waitForIdle()
        ui.activityRule.scenario.onActivity { activity ->
            val secure = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE
            assertEquals("Activity screenshot protection", expected, secure != 0)
        }
    }

    private fun backgroundAndResume() {
        ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitForIdle()
    }

    @Test fun createLockRejectIncorrectPinUnlockAndDisable() {
        val app = ui.activity.applicationContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.MODEL.contains("sdk", ignoreCase = true)
            && app.packageName == "dev.listva.debug") { "Requires a disposable SDK emulator and debug APK" }
        val prefs = app.getSharedPreferences("lock", Context.MODE_PRIVATE)
        check(prefs.all.isEmpty()) { "Refusing to modify existing lock settings" }
        val alias = "listva.pin.v1"
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existingKey = keys.containsAlias(alias)
        val pin = SecureRandom().nextInt(1000000).toString().padStart(6, '0')
        val wrong = pin.dropLast(1) + if (pin.last() == '0') "1" else "0"
        val inputs = ui.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        try {
            assertSecure(false)
            ui.onNodeWithContentDescription(tr("Настройки", "Settings"), useUnmergedTree = true).performClick()
            text("Настроить PIN", "Set PIN").performScrollTo().performClick()
            inputs.assertCountEquals(2)
            inputs[0].performTextReplacement(pin)
            inputs[1].performTextReplacement(wrong)
            text("Включить", "Enable").assertIsNotEnabled()
            inputs[1].performTextReplacement(pin)
            text("Включить", "Enable").performScrollTo().assertIsEnabled().performClick()
            awaitLabel("Отключить PIN", "Disable PIN")
            assertTrue(prefs.contains("pin"))
            assertNotEquals(pin, prefs.getString("pin", null))
            assertSecure(true)

            backgroundAndResume()
            awaitLabel("Открыть", "Unlock")
            assertSecure(true)
            inputs.assertCountEquals(1)
            inputs[0].performTextReplacement(wrong)
            text("Открыть", "Unlock").performScrollTo().assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            awaitLabel("Неверный PIN", "Incorrect PIN")
            text("Неверный PIN", "Incorrect PIN").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            )
            assertEquals(1, prefs.getInt("fails", 0))
            text("Открыть", "Unlock").assertIsDisplayed()

            inputs[0].performTextReplacement(pin)
            text("Открыть", "Unlock").performScrollTo().assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            awaitLabel("Открыть", "Unlock", false)
            assertEquals(0, prefs.getInt("fails", -1))
            assertSecure(true)

            text("Отключить PIN", "Disable PIN").performScrollTo().performClick()
            inputs[0].performTextReplacement(pin)
            text("Отключить", "Disable").performScrollTo().performClick()
            awaitLabel("Настроить PIN", "Set PIN")
            assertFalse(prefs.contains("pin"))
            assertSecure(false)
            backgroundAndResume()
            text("Открыть", "Unlock").assertDoesNotExist()
            text("Настроить PIN", "Set PIN").assertExists()
        } finally {
            check(prefs.edit().clear().commit())
            if (!existingKey && keys.containsAlias(alias)) keys.deleteEntry(alias)
            refreshWidgets(app)
        }
    }
}
