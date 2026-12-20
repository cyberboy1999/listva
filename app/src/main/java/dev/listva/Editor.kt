package dev.listva

import androidx.core.net.toUri

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import java.text.DateFormat
import java.util.Date
import android.content.Intent
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import java.util.UUID

private val markup=Regex("""(\*\*|__|~~|\*)(.+?)\1""")
internal val checklistLine = Regex("""^([ \t]*)- \[([ x])] (.*)$""")
private val rich=VisualTransformation { value->
    val styled=buildAnnotatedString {
        append(value)
        markup.findAll(value.text).forEach { m->
            val style=when(m.groupValues[1]){
                "**"->SpanStyle(fontWeight=FontWeight.Bold)
                "__"->SpanStyle(textDecoration=TextDecoration.Underline)
                "~~"->SpanStyle(textDecoration=TextDecoration.LineThrough)
                else->SpanStyle(fontStyle=FontStyle.Italic)
            }
            addStyle(style,m.range.first,m.range.last+1)
        }
        Regex("(?m)^# .+").findAll(value.text).forEach{
            addStyle(SpanStyle(fontSize=23.sp,fontWeight=FontWeight.Bold),it.range.first,it.range.last+1)
        }
    }
    TransformedText(styled,OffsetMapping.Identity)
}

@Composable
private fun EditorSymbol(
    symbol: String,
    label: String,
    modifier: Modifier = Modifier,
    size: TextUnit = 18.sp,
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    onClick: () -> Unit
) {
    TextButton(onClick, modifier.semantics { contentDescription = label }, contentPadding = contentPadding) {
        Text(symbol, Modifier.clearAndSetSemantics {}, fontSize = size)
    }
}

@Composable fun Editor(vm:Library,n:Note){
    val ctx=LocalContext.current
    var blocks by rememberSaveable{mutableStateOf(hasInlineMedia(n.media))}
    var editingSource by rememberSaveable { mutableStateOf(false) }
    val lines = remember(n.body) { n.body.lines() }
    val hasChecklist = remember(lines) { lines.any { checklistLine.matches(it) } }
    var menu by remember{mutableStateOf(false)}
    var history by remember{mutableStateOf(false)}
    var formatting by remember { mutableStateOf(false) }
    var details by rememberSaveable { mutableStateOf(false) }
    var value by remember{mutableStateOf(TextFieldValue(n.body,TextRange(n.body.length)))}
    val field=value.copy(text=n.body)
    fun write(next:TextFieldValue){value=next;if(next.text!=n.body)vm.edit(n.copy(body=next.text))}
    fun insert(before:String,after:String=""){
        val a=field.selection.min
        val b=field.selection.max
        val text=n.body.substring(0,a)+before+n.body.substring(a,b)+after+n.body.substring(b)
        write(TextFieldValue(text,TextRange(a+before.length,b+before.length)))
    }
    val colors=MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(palette.getOrNull(n.color)?:Color.Transparent)){
        Row(Modifier.fillMaxWidth().padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically){
            Tool(Icons.Default.Check,tr("Готово","Done")){
                if(n.title.isNotBlank()||n.body.isNotBlank()||n.media!="[]"||n.due>0)vm.store(n)
                vm.close()
            }
            EditorSymbol("↶",tr("Отменить правку","Undo"),size=24.sp){vm.backEdit(false)}
            EditorSymbol("↷",tr("Повторить правку","Redo"),size=24.sp){vm.backEdit(true)}
            Spacer(Modifier.weight(1f))
            Tool(if(n.favorite)Icons.Default.Favorite else Icons.Default.FavoriteBorder,tr("Избранное","Favorite")){vm.edit(n.copy(favorite=!n.favorite))}
            Box{
                Tool(Icons.Default.MoreVert,tr("Ещё","More")){menu=true}
                DropdownMenu(menu,{menu=false}){
                    DropdownMenuItem({Text(if(blocks)tr("Обычный редактор","Plain editor") else tr("Блоки и вложения","Blocks and attachments"))},{blocks=!blocks;menu=false})
                    fun finish(row:Note){vm.edit(row);vm.close()}
                    DropdownMenuItem({Text(if(n.pinned)tr("Открепить","Unpin") else tr("Закрепить","Pin"))},{menu=false;vm.edit(n.copy(pinned=!n.pinned))})
                    DropdownMenuItem({Text(tr("История","History"))},{menu=false;history=true})
                    DropdownMenuItem({Text(tr("Дублировать","Duplicate"))},{
                        val copy=n.copy(id=UUID.randomUUID().toString(),history="[]",due=0,repeatRule="",created=System.currentTimeMillis(),modified=System.currentTimeMillis())
                        vm.open(copy,true)
                    })
                    DropdownMenuItem({Text(tr("Поделиться текстом","Share text"))},{
                        menu=false
                        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,n.title+"\n"+n.body),null))
                    })
                    if(n.status!=0)DropdownMenuItem({Text(tr("Восстановить","Restore"))},{finish(n.copy(status=0))})
                    if(n.status==0)DropdownMenuItem({Text(tr("В архив","Archive"))},{finish(n.copy(status=1))})
                    if(n.status!=2)DropdownMenuItem({Text(tr("В корзину","Move to trash"))},{finish(n.copy(status=2))})
                }
            }
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal=20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
            val titleStyle=MaterialTheme.typography.headlineMedium.copy(fontWeight=FontWeight.Bold,color=colors.onSurface)
            val titleLabel=tr("Заголовок","Title")
            BasicTextField(n.title,{vm.edit(n.copy(title=it))},Modifier.fillMaxWidth().padding(top=8.dp)
                .semantics{contentDescription=titleLabel},textStyle=titleStyle,
                cursorBrush=SolidColor(colors.primary),decorationBox={inner->
                    Box{if(n.title.isEmpty())Text(titleLabel,style=titleStyle,color=colors.onSurface.copy(.45f));inner()}
                })
            if(blocks) BlockEditor(n,vm::edit) else if (hasChecklist && !editingSource) {
                ChecklistBody(lines, { vm.edit(n.copy(body = it)) })
                TextButton({ editingSource = true }) { Text(tr("Редактировать текст", "Edit text")) }
            } else {
            if (editingSource) {
                TextButton({ editingSource = false }) { Text(tr("Показать чек-лист", "Show checklist")) }
            }
            Box {
                TextButton({ formatting = true }) { Text(tr("Формат текста", "Text formatting")) }
                DropdownMenu(formatting, { formatting = false }) {
                    listOf(
                        Triple("☑","- [ ] ",tr("Добавить пункт чек-листа","Add checklist item")),
                        Triple("H","# ",tr("Заголовок раздела","Section heading")),
                        Triple("B","**",tr("Полужирный","Bold")),
                        Triple("I","*",tr("Курсив","Italic")),
                        Triple("U","__",tr("Подчёркнутый","Underline")),
                        Triple("S","~~",tr("Зачёркнутый","Strikethrough")),
                        Triple("•","• ",tr("Маркированный список","Bulleted list")),
                        Triple("1.","1. ",tr("Нумерованный список","Numbered list")),
                        Triple("→","    ",tr("Отступ","Indent"))
                    ).forEachIndexed{i,(symbol,markup,label)->
                        DropdownMenuItem(text = { Text(label) }, leadingIcon = {
                            Text(symbol, Modifier.clearAndSetSemantics {})
                        }, onClick = {
                            formatting = false
                            if(i in 2..5)insert(markup,markup) else insert((if(i!=8 && field.selection.min>0 && n.body[field.selection.min-1]!='\n')"\n" else "")+markup)
                        })
                    }
                }
            }
            val noteLabel=tr("Заметка","Note")
            BasicTextField(field,::write,Modifier.fillMaxWidth().heightIn(min=135.dp)
                .semantics{contentDescription=noteLabel},
                textStyle=MaterialTheme.typography.bodyLarge.copy(color=colors.onSurface,fontSize=18.sp,lineHeight=27.sp),
                cursorBrush=SolidColor(colors.primary),visualTransformation=rich,
                decorationBox={inner->Box{if(n.body.isEmpty())Text(noteLabel,color=colors.onSurface.copy(.55f));inner()}})
            }
            Regex("https?://[^\\s]+").findAll(n.body).take(20).forEach{m->
                TextButton({runCatching{ctx.startActivity(Intent(Intent.ACTION_VIEW,m.value.toUri()))}}){Text(m.value,maxLines=2)}
            }
            HorizontalDivider()
            AlarmPanel(n,vm::edit)
            if(!blocks) AttachmentPanel(n.media,null,{vm.quick.also{vm.quick=""}}){media->vm.draft?.takeIf{it.id==n.id}?.let{vm.edit(it.copy(media=media))}}
            TextButton({ details = !details }) {
                Text(if (details) tr("Скрыть свойства", "Hide properties") else tr("Свойства заметки", "Note properties"))
            }
            if (details) {
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    OutlinedTextField(n.folder,{vm.edit(n.copy(folder=it))},Modifier.weight(1f),singleLine=true,label={Text(tr("Папка","Folder"))})
                    OutlinedTextField(n.tags,{vm.edit(n.copy(tags=it))},Modifier.weight(1f),singleLine=true,label={Text(tr("Теги","Tags"))})
                }
                Choices(listOf(tr("Без цвета","None"),tr("Мёд","Honey"),tr("Мята","Mint"),tr("Небо","Sky"),tr("Роза","Rose")),n.color){vm.edit(n.copy(color=it))}
                ExportPanel(listOf(n))
                Text(stamp(n.modified),style=MaterialTheme.typography.labelSmall)
            }
            Spacer(Modifier.height(40.dp))
        }
    }
    if(history)AlertDialog({history=false},title={Text(tr("История","History"))},text={
        Column(Modifier.verticalScroll(rememberScrollState())){
            val items=versions(n)
            if(items.isEmpty())Text(tr("Нет предыдущих версий","No earlier versions"))
            items.forEach{item->TextButton({vm.edit(item.copy(id=n.id));history=false}){
                Text(stamp(item.modified)+"\n"+item.title+" "+item.body.take(80))
            }}
        }
    },confirmButton={TextButton({history=false}){Text(tr("Закрыть","Close"))}})
}

@Composable
internal fun ChecklistBody(lines: List<String>, onChange: (String) -> Unit, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface, fontSize = 18.sp)
    var focusLine by remember { mutableStateOf<Int?>(null) }
    lines.forEachIndexed { index, line ->
        val item = checklistLine.matchEntire(line)
        if (item == null) {
            Text(rich.filter(AnnotatedString(line)).text, style = style)
        } else {
            val (indent, mark, label) = item.destructured
            val checked = mark == "x"
            val name = tr("Пункт чек-листа", "Checklist item")
            val textLabel = tr("Текст пункта", "Item text")
            val requester = remember { FocusRequester() }
            fun replace(value: String) {
                onChange(lines.toMutableList().apply { this[index] = value }.joinToString("\n"))
            }
            Row(
                Modifier.fillMaxWidth().padding(start = (indent.length.coerceAtMost(20) * 4).dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(
                    checked,
                    { replace("$indent- [${if (it) "x" else " "}] $label") },
                    Modifier.semantics { contentDescription = label.ifBlank { name } },
                    enabled = enabled
                )
                BasicTextField(
                    label,
                    { replace("$indent- [$mark] ${it.lines().joinToString(" ")}") },
                    Modifier.weight(1f).focusRequester(requester).semantics { contentDescription = textLabel },
                    enabled = enabled,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    textStyle = style.copy(textDecoration = if (checked) TextDecoration.LineThrough else TextDecoration.None),
                    cursorBrush = SolidColor(colors.primary),
                    decorationBox = { inner ->
                        Box {
                            if (label.isEmpty()) Text(name, style = style, color = colors.onSurface.copy(.55f))
                            inner()
                        }
                    }
                )
            }
            if (focusLine == index) LaunchedEffect(index) {
                requester.requestFocus()
                focusLine = null
            }
        }
    }
    TextButton({
        focusLine = if (lines.last().isEmpty()) lines.lastIndex else lines.size
        onChange((if (lines.last().isEmpty()) lines.dropLast(1) else lines).plus("- [ ] ").joinToString("\n"))
    }, enabled = enabled) { Text(tr("Добавить пункт", "Add item")) }
}
