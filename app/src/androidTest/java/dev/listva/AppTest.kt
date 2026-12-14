package dev.listva

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Rule as JunitRule
import java.util.UUID

/** Run on a disposable emulator. Every test owns only its UUID-tagged synthetic note. */
class AppTest {
    @get:JunitRule val ui = createAndroidComposeRule<MainActivity>()
    private val marker = "Leaf" + UUID.randomUUID().toString().take(8)
    private val dao get() = db(ui.activity).dao()

    @After fun cleanUp() {
        runBlocking {
            dao.all().filter { it.title == marker }.forEach { dao.remove(it.id) }
        }
        restoreAlarms(ui.activity)
    }

    private fun icon(ru: String, en: String) = ui.onNodeWithContentDescription(tr(ru, en),useUnmergedTree=true)
    private fun label(ru: String, en: String) = ui.onNodeWithText(tr(ru, en))
    private fun waitForCard() {
        ui.waitUntil(10000) { ui.onAllNodesWithText(marker).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(marker).assertIsDisplayed()
    }
    private fun waitForSave(matches: (Note) -> Boolean) {
        ui.waitUntil(10000) {
            runBlocking { dao.all().any { it.title == marker && matches(it) } }
        }
    }

    @Test fun editSaveSearchAndReopen() {
        icon("Создать","Create").performClick()
        ui.onAllNodes(hasSetTextAction())[0].performTextReplacement(marker)
        ui.onAllNodes(hasSetTextAction())[1].performTextReplacement("Birch path")
        icon("Готово","Done").performClick()
        waitForSave { it.body == "Birch path" }
        waitForCard()
        ui.onNode(hasSetTextAction()).performTextReplacement("NoMatch" + marker)
        ui.waitUntil(10000) { ui.onAllNodesWithText(marker).fetchSemanticsNodes().isEmpty() }
        ui.onNode(hasSetTextAction()).performTextReplacement(marker.take(8))
        waitForCard()
        ui.onNodeWithText(marker).performClick()
        ui.onNode(hasSetTextAction() and hasText("Birch path")).performTextReplacement("Birch tree")
        icon("Готово","Done").performClick()
        waitForSave { it.body == "Birch tree" }
        ui.activityRule.scenario.recreate()
        waitForCard()
        ui.onNodeWithText("Birch tree").assertIsDisplayed()
    }

    @Test fun checklistToggleSurvivesReopen() {
        icon("Ещё", "More").performClick()
        label("Создать список", "New checklist").performClick()
        ui.onAllNodes(hasSetTextAction())[0].performTextReplacement(marker)
        ui.onAllNodes(hasSetTextAction())[1].performTextReplacement("- [ ] Tea")
        val box = ui.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox) and isToggleable())
        box.performScrollTo().assertIsOff().performClick().assertIsOn()
        icon("Готово", "Done").performClick()
        waitForSave { it.body == "- [x] Tea" }
        waitForCard()
        ui.onNodeWithText(marker).performClick()
        box.performScrollTo().assertIsOn().performClick().assertIsOff()
        icon("Готово", "Done").performClick()
        waitForSave { it.body == "- [ ] Tea" }
    }

    @Test fun archiveTrashRestore() {
        runBlocking { dao.put(Note(title = marker)) }
        fun selectCard() {
            waitForCard()
            ui.onNodeWithText(marker).performSemanticsAction(SemanticsActions.OnLongClick)
        }
        selectCard()
        // The archive chip and toolbar button share the same label in English.
        ui.onNode(hasText(tr("В архив","Archive")) and
            SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
            .performClick()
        waitForSave { it.status == 1 }
        label("Архив","Archive").performScrollTo().performClick()
        selectCard()
        icon("Удалить","Delete").performClick()
        waitForSave { it.status == 2 }
        label("Корзина","Trash").performScrollTo().performClick()
        selectCard()
        label("Вернуть","Restore").performClick()
        waitForSave { it.status == 0 }
        label("Все","All").performScrollTo().performClick()
        waitForCard()
    }

    @Test fun switchThemesAndRestoreSetting() {
        val prefs = ui.activity.getSharedPreferences("ui", 0)
        val before = prefs.getInt("theme", 0)
        try {
            icon("Настройки","Settings").performClick()
            listOf(tr("Светлая","Light"), tr("Тёмная","Dark"), "AMOLED").forEachIndexed { index, text ->
                ui.onNodeWithText(text).performScrollTo().performClick().assertIsSelected()
                assertEquals(index + 1, prefs.getInt("theme", -1))
            }
            ui.activityRule.scenario.recreate()
            ui.onNodeWithText("AMOLED").assertIsSelected()
        } finally {
            prefs.edit().putInt("theme", before).commit()
        }
    }

    @Test fun calendarPeriodsAndUpcoming() {
        val future = System.currentTimeMillis() + 3600000
        runBlocking { dao.put(Note(title = marker, due = future)) }
        icon("Календарь","Calendar").performClick()
        label("Месяц","Month").assertIsSelected()
        label("Неделя","Week").performClick().assertIsSelected()
        label("День","Day").performClick().assertIsSelected()
        label("Ближайшие","Upcoming").performScrollTo().performClick()
        waitForCard()
        ui.onNodeWithText(marker).performClick()
        ui.onNode(hasSetTextAction() and hasText(marker)).assertExists()
        icon("Готово","Done").performClick()
        ui.onNode(hasText(tr("Сегодня","Today")) and SemanticsMatcher.expectValue(SemanticsProperties.Role,Role.Button)).performClick()
        label("За период","Period").assertIsSelected()
    }
}


