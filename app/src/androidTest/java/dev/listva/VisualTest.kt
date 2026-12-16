package dev.listva

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.io.File

class VisualTest {
    @get:Rule val ui=createAndroidComposeRule<MainActivity>()
    @Test fun gallery(){
        val inst=InstrumentationRegistry.getInstrumentation()
        val path=InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        val dir=if(path!=null) File(path) else File(inst.targetContext.filesDir,"screens")
        dir.mkdirs()
        val prefs=ui.activity.getSharedPreferences("ui",0)
        val before=prefs.getInt("theme",0)
        val dao=db(ui.activity).dao()
        val rows=listOf(
            Note(title=tr("Воскресная прогулка","Sunday walk"),body=tr("Встретиться у набережной. Взять плёнку для камеры.","Meet at the waterfront. Bring a roll of film."),pinned=true,color=1),
            Note(title=tr("На рынок","Market list"),body=tr("- [ ] Базилик\n- [x] Хлеб\n- [ ] Лимоны","- [ ] Basil\n- [x] Bread\n- [ ] Lemons"),due=System.currentTimeMillis()+3600000),
            Note(title=tr("Книги","Reading list"),body=tr("Путешествие к центру Земли","Journey to the Centre of the Earth"),color=2,favorite=true))
        fun tap(ru:String,en:String){ui.onNodeWithContentDescription(tr(ru,en),useUnmergedTree=true).performClick()}
        fun capture(name:String){
            ui.waitForIdle()
            Thread.sleep(420)
            val automation = inst.uiAutomation
            val foreground = automation.rootInActiveWindow?.packageName?.toString()
                ?: android.os.ParcelFileDescriptor.AutoCloseInputStream(
                    automation.executeShellCommand("dumpsys window")
                ).bufferedReader().useLines { lines ->
                    val focused = lines.firstOrNull { it.trimStart().startsWith("mCurrentFocus=Window{") }
                    focused?.substringAfter(" u0 ", "")?.substringBefore('/')?.takeIf { it.isNotBlank() }
                }
            check(foreground == inst.targetContext.packageName) {
                "Capture $name blocked by foreground window: $foreground"
            }
            val image=checkNotNull(inst.uiAutomation.takeScreenshot())
            File(dir,"$name.png").outputStream().use{check(image.compress(Bitmap.CompressFormat.PNG,100,it))}
            image.recycle()
        }
        try {
            runBlocking{dao.insertAll(rows)}
            listOf(tr("Светлая","Light"),tr("Тёмная","Dark"),"AMOLED").forEachIndexed{i,t->
                tap("Настройки","Settings")
                ui.onNodeWithText(t).performScrollTo().performClick()
                capture("$i-settings")
                tap("Заметки","Notes")
                capture("$i-notes")
                ui.onNodeWithText(rows[0].title).performClick()
                capture("$i-editor")
                // Close the read-only preview without queueing a save that can outlive fixture cleanup.
                ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
                tap("Сегодня","Today")
                capture("$i-today")
                tap("Задачи","Tasks")
                capture("$i-tasks")
                tap("Календарь","Calendar")
                capture("$i-calendar")
            }
        }finally{
            prefs.edit().putInt("theme",before).commit()
            runBlocking{rows.forEach{dao.remove(it.id)}}
        }
    }
}
