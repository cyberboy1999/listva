package dev.listva

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import org.json.JSONArray

private const val BREAK="\n\n"
private sealed interface Block {
    data class Paragraph(val text:String):Block
    data class File(val item:Attachment):Block
}

fun hasInlineMedia(media:String):Boolean = attachments(media).any { it.after!=null }

@Composable
fun BlockEditor(note:Note,edit:(Note)->Unit) {
    var focus by remember(note.id) { mutableStateOf<Int?>(null) }
    val layout=BlockLayout(note,edit,focus){focus=it}
    AttachmentPanel(note.media,layout){ media ->
        val files=attachments(media)
        val count=note.body.split(BREAK).size
        val merged=files.map { file->file.copy(after=file.after ?: count).json() }
        edit(note.copy(media=JSONArray(merged).toString()))
    }
}

// Plain-text exports stay readable. Attachments store the number of preceding paragraphs.
// Clamp after edits made in the continuous editor, keeping the order of the JSON array.
internal class BlockLayout(
    private val note:Note,
    private val edit:(Note)->Unit,
    private val focus:Int?,
    private val request:(Int?)->Unit
) {
    private val rows=mutableListOf<Block>()
    private val filePositions=mutableListOf<Int>()
    val lastIndex get()=rows.lastIndex
    init {
        val paragraphs=note.body.split(BREAK)
        var at=0
        attachments(note.media).forEach { file ->
            val to=(file.after ?: paragraphs.size).coerceIn(at,paragraphs.size)
            while(at<to) rows.add(Block.Paragraph(paragraphs[at++]))
            filePositions.add(rows.size)
            rows.add(Block.File(file))
        }
        while(at<paragraphs.size) rows.add(Block.Paragraph(paragraphs[at++]))
    }
    fun fileIndex(i:Int)=filePositions[i]
    private fun save(next:List<Block>) {
        val parts=mutableListOf<String>()
        val media=JSONArray()
        next.forEach { block ->
            when(block) {
                is Block.Paragraph -> parts.addAll(block.text.split(BREAK))
                is Block.File -> media.put(block.item.copy(after=parts.size).json())
            }
        }
        edit(note.copy(body=parts.joinToString(BREAK),media=media.toString()))
    }
    fun move(index:Int,delta:Int) {
        save(rows.toMutableList().apply { add(index+delta,removeAt(index)) })
    }
    fun insert(index:Int) {
        request(index)
        save(rows.toMutableList().apply { add(index,Block.Paragraph("")) })
    }
    private fun replace(index:Int,content:String) {
        val blocks=content.split(BREAK)
        if(blocks.size>1) request(index+blocks.lastIndex)
        save(rows.toMutableList().apply { this[index]=Block.Paragraph(content) })
    }

    @Composable
    fun TextBefore(file:Int,enabled:Boolean) {
        val start=if(file==0) 0 else filePositions[file-1]+1
        val end=filePositions.getOrNull(file) ?: rows.size
        for(i in start until end) key(i) {
            val text=(rows[i] as Block.Paragraph).text
            var value by remember { mutableStateOf(TextFieldValue(text,TextRange(text.length))) }
            val field=value.copy(text=text)
            val requester=remember { FocusRequester() }
            val lines = remember(text) { text.lines() }
            val hasChecklist = remember(lines) { lines.any { checklistLine.matches(it) } }
            var editText by remember { mutableStateOf(false) }
            val showChecklist = hasChecklist && !editText
            var menu by remember { mutableStateOf(false) }
            var remove by remember { mutableStateOf(false) }
            if(focus==i && enabled && !showChecklist) LaunchedEffect(i) {
                requester.requestFocus()
                request(null)
            }
            Surface(shape=RoundedCornerShape(14.dp),color=MaterialTheme.colorScheme.surface) {
                Row(Modifier.fillMaxWidth().padding(start=12.dp),verticalAlignment=Alignment.Top) {
                    if (showChecklist) {
                        Column(Modifier.weight(1f)) {
                            ChecklistBody(lines, { replace(i, it) }, enabled)
                        }
                    } else BasicTextField(field,{
                        value=it
                        if(text!=it.text) replace(i,it.text)
                    },Modifier.weight(1f).focusRequester(requester).heightIn(min=50.dp).padding(vertical=13.dp),
                        enabled=enabled,
                        cursorBrush=SolidColor(MaterialTheme.colorScheme.primary),
                        textStyle=MaterialTheme.typography.bodyLarge.copy(color=MaterialTheme.colorScheme.onSurface),
                        decorationBox={inner->
                            Box {
                                if(text.isEmpty()) Text(tr("Текст","Text"),color=MaterialTheme.colorScheme.onSurfaceVariant)
                                inner()
                            }
                        })
                    Box {
                        val actions = tr("Действия с текстовым блоком ${i + 1}", "Text block ${i + 1} actions")
                        IconButton(
                            onClick = { menu = true },
                            modifier = Modifier.semantics { contentDescription = actions },
                            enabled = enabled
                        ) {
                            Text("•••", Modifier.clearAndSetSemantics {})
                        }
                        DropdownMenu(menu,{menu=false}) {
                            @Composable fun action(label:String,run:()->Unit) {
                                DropdownMenuItem({ Text(label) },{menu=false;run()})
                            }
                            action(tr("Текст после","Text after")){insert(i+1)}
                            if (hasChecklist) action(
                                if (showChecklist) tr("Редактировать текст", "Edit text")
                                else tr("Показать чек-лист", "Show checklist")
                            ) { editText = !editText }
                            if(!showChecklist && field.selection.min in 1 until text.length) {
                                action(tr("Разделить у курсора","Split at cursor")){
                                    val offset=field.selection.min
                                    replace(i,text.take(offset)+BREAK+text.drop(offset))
                                }
                            }
                            if(i>0) action(tr("Выше","Move up")){move(i,-1)}
                            if(i<lastIndex) action(tr("Ниже","Move down")){move(i,1)}
                            if(i>0 && rows[i-1] is Block.Paragraph) {
                                action(tr("Слить с предыдущим","Merge with previous")) {
                                    val old=(rows[i-1] as Block.Paragraph).text
                                    save(rows.toMutableList().apply {
                                        removeAt(i)
                                        this[i-1]=Block.Paragraph(old+"\n"+text)
                                    })
                                }
                            }
                            if(text.isNotEmpty() || rows.size-filePositions.size>1)
                                action(tr("Удалить блок","Delete block")){remove=true}
                        }
                    }
                }
            }
            if(remove) AlertDialog({remove=false},title={Text(tr("Удалить блок текста?","Delete text block?"))},
                confirmButton={TextButton({
                    remove=false
                    save(rows.toMutableList().apply {removeAt(i)})
                }){Text(tr("Удалить","Delete"))}},
                dismissButton={TextButton({remove=false}){Text(tr("Отмена","Cancel"))}})
        }
    }
}
