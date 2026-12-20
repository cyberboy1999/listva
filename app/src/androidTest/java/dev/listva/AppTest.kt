package dev.listva

import android.content.pm.PackageManager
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

    @Test fun attachmentRenameHasTitleAndCancel() {
        val hash = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val attachment = Attachment(hash, "Example.txt", "text/plain", 0)
        val note = Note(title = marker, media = "[${attachment.json()}]")
        runBlocking { dao.put(note) }
        waitForCard()
        ui.onNodeWithText(marker).performClick()
        ui.onNode(
            hasContentDescription("Действия с вложением: Example.txt") or
                hasContentDescription("Attachment actions: Example.txt")
        ).performScrollTo().performClick()
        label("Название и подпись", "Name and caption").performClick()
        val dialogTitle = label("Переименовать вложение", "Rename attachment")
        dialogTitle.assertIsDisplayed()
        ui.onNode(hasSetTextAction() and hasText("Example.txt")).performTextReplacement("Discarded.txt")
        label("Отмена", "Cancel").performClick()
        dialogTitle.assertDoesNotExist()
        ui.onNodeWithText("Example.txt").assertExists()
        assertEquals(note.media, runBlocking { dao.get(note.id)?.media })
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

    @Test fun editorToolsOpenOnDemand() {
        icon("Создать", "Create").performClick()
        ui.onAllNodes(hasSetTextAction()).assertCountEquals(2)
        ui.onAllNodes(hasSetTextAction())[0].performTextReplacement(marker)
        label("Галерея", "Gallery").assertDoesNotExist()
        label("Полужирный", "Bold").assertDoesNotExist()

        label("Формат текста", "Text formatting").performClick()
        label("Добавить пункт чек-листа", "Add checklist item").performClick()
        ui.onNode(hasContentDescription(tr("Текст пункта", "Item text")) and hasSetTextAction())
            .performTextReplacement("Tea")

        label("＋ Вложение", "＋ Attachment").performScrollTo().performClick()
        label("Галерея", "Gallery").assertIsDisplayed()
        label("Рисунок", "Draw").performClick()
        label("Отмена", "Cancel").assertIsDisplayed().performClick()
        label("Свойства заметки", "Note properties").performScrollTo().performClick()
        val folder = ui.onNode(hasSetTextAction() and hasText(tr("Папка", "Folder")))
        folder.performTextReplacement("Groceries")
        label("Скрыть свойства", "Hide properties").performScrollTo().performClick()
        folder.assertDoesNotExist()
        icon("Готово", "Done").performClick()
        waitForSave { it.folder == "Groceries" && it.body == "- [ ] Tea" }
    }

    @Test fun checklistToggleSurvivesReopen() {
        icon("Ещё", "More").performClick()
        label("Создать список", "New checklist").performClick()
        ui.onAllNodes(hasSetTextAction())[0].performTextReplacement(marker)
        val itemText = tr("Текст пункта", "Item text")
        val itemField = ui.onNode(hasContentDescription(itemText) and hasSetTextAction())
        itemField.performTextReplacement("Tea")
        itemField.assertTextEquals("Tea")
        ui.onNodeWithText("- [ ] Tea", substring = true).assertDoesNotExist()
        val box = ui.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox) and isToggleable())
        box.performScrollTo().assertIsOff().performClick().assertIsOn()
        icon("Готово", "Done").performClick()
        waitForSave { it.body == "- [x] Tea" }
        waitForCard()
        ui.onNodeWithText(marker).performClick()
        itemField.assertTextEquals("Tea")
        box.performScrollTo().assertIsOn().performClick().assertIsOff()
        label("Редактировать текст", "Edit text").performScrollTo().performClick()
        ui.onNode(hasSetTextAction() and hasText("- [ ] Tea"))
            .performTextReplacement("Shopping\n- [ ] Tea\n  - [x] Milk")
        box.assertDoesNotExist()
        label("Показать чек-лист", "Show checklist").performScrollTo().performClick()
        ui.onNodeWithText("Shopping").assertIsDisplayed()
        ui.onNodeWithContentDescription("Milk").assertIsOn()
        label("Добавить пункт", "Add item").performScrollTo().performClick()
        ui.onAllNodes(hasContentDescription(itemText) and hasSetTextAction())[2]
            .performTextReplacement("Bread")
        icon("Готово", "Done").performClick()
        waitForSave { it.body == "Shopping\n- [ ] Tea\n  - [x] Milk\n- [ ] Bread" }
        waitForCard()
        ui.onNodeWithText(marker).performClick()
        icon("Ещё", "More").performClick()
        label("Блоки и вложения", "Blocks and attachments").performClick()
        ui.onNodeWithContentDescription("Milk").assertIsOn()
        ui.onNodeWithText("- [x] Milk", substring = true).assertDoesNotExist()
        icon("Действия с текстовым блоком 1", "Text block 1 actions").performScrollTo().performClick()
        label("Удалить блок", "Delete block").performClick()
        label("Удалить блок текста?", "Delete text block?").assertIsDisplayed()
        label("Отмена", "Cancel").performClick()
        ui.onNodeWithContentDescription("Milk").assertIsOn()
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

    @Test fun settingsShowsInstalledVersion() {
        val activity = ui.activity
        val version = checkNotNull(activity.packageManager.getPackageInfo(
            activity.packageName, PackageManager.PackageInfoFlags.of(0L)
        ).versionName)
        icon("Настройки", "Settings").performClick()
        ui.onNodeWithText("Listva  $version").performScrollTo().assertIsDisplayed()
    }

    @Test fun reminderDiagnosticsOpensFromSettings() {
        val dialogTitle = label("Диагностика", "Diagnostics")
        dialogTitle.assertDoesNotExist()
        icon("Настройки", "Settings").performClick()
        label("Диагностика напоминаний", "Reminder diagnostics").performScrollTo().performClick()
        dialogTitle.assertIsDisplayed()
        ui.onNodeWithText(tr("Точные сигналы", "Exact alarms"), substring = true).assertExists()
        label("Закрыть", "Close").performClick()
        dialogTitle.assertDoesNotExist()
    }

    @Test fun switchThemesAndRestoreSetting() {
        val prefs = ui.activity.getSharedPreferences("ui", 0)
        val before = prefs.getInt("theme", 0)
        val savedTextSize = prefs.getFloat("scale", 1f)
        val hadTextSize = prefs.contains("scale")
        try {
            icon("Настройки","Settings").performClick()
            val slider = ui.onNodeWithContentDescription(tr("Размер текста", "Text size"))
            slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "${(savedTextSize * 100).toInt()}%"))
            val targetTextSize = if (savedTextSize == 1.25f) 1f else 1.25f
            slider.performSemanticsAction(SemanticsActions.SetProgress) { action ->
                check(action(targetTextSize))
            }
            slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "${(targetTextSize * 100).toInt()}%"))
            assertEquals(targetTextSize, prefs.getFloat("scale", 0f), 0f)
            listOf(tr("Светлая","Light"), tr("Тёмная","Dark"), "AMOLED").forEachIndexed { index, text ->
                ui.onNodeWithText(text).performScrollTo().performClick().assertIsSelected()
                assertEquals(index + 1, prefs.getInt("theme", -1))
            }
            ui.activityRule.scenario.recreate()
            ui.onNodeWithText("AMOLED").assertIsSelected()
        } finally {
            val restore = prefs.edit().putInt("theme", before)
            if (hadTextSize) restore.putFloat("scale", savedTextSize) else restore.remove("scale")
            restore.commit()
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


