package dev.listva

import androidx.core.content.edit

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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import java.text.DateFormat
import java.util.Date
import androidx.compose.foundation.lazy.staggeredgrid.*
import java.time.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.automirrored.filled.List

@Composable fun Heading(text:String){
    Text(text,fontSize=32.sp,fontWeight=FontWeight.Bold,letterSpacing=(-1).sp)
}
@Composable fun Tool(icon:ImageVector,label:String,click:()->Unit){
    IconButton(click, modifier = Modifier.semantics { contentDescription = label }) {
        Icon(icon, null, tint=MaterialTheme.colorScheme.primary)
    }
}
fun stamp(t:Long)=DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(t))

@OptIn(ExperimentalFoundationApi::class)
@Composable fun LibraryScreen(vm:Library,notes:List<Note>,title:String,tab:Int,grid:Boolean,
                              setup: @Composable () -> Unit, toggle:()->Unit){
    val query by vm.query.collectAsState()
    var filter by rememberSaveable(tab){mutableIntStateOf(0)}
    var folder by rememberSaveable(tab){mutableStateOf("")}
    val prefs=LocalContext.current.getSharedPreferences("ui",0)
    var sort by rememberSaveable{mutableIntStateOf(prefs.getInt("sort",0))}
    var order by remember{mutableStateOf(prefs.getString("order","").orEmpty().split(",").filter{it.isNotBlank()})}
    val state=rememberLazyStaggeredGridState()
    var moving by remember{mutableStateOf<String?>(null)}
    var shift by remember{mutableStateOf(Offset.Zero)}
    var menu by remember{mutableStateOf(false)}
    var media by remember{mutableStateOf(false)}
    var selected by remember(tab){mutableStateOf(setOf<String>())}
    var confirm by remember{mutableStateOf(false)}
    val picked=notes.filter{it.id in selected}
    val labels=listOf(tr("Все","All"),tr("Избранное","Favorites"),tr("Закреплено","Pinned"),tr("Архив","Archive"),tr("Корзина","Trash"))
    val end by produceState(System.currentTimeMillis(),tab){
        while(true){
            value=LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            kotlinx.coroutines.delay(30000)
        }
    }
    val shown=remember(notes,tab,filter,sort,folder,end,order){
        val rows=notes.filter{n->when(tab){
            1->n.status!=2 && !n.done && n.due in 1 until end
            2->n.status!=2 && n.due>0 && n.done==(filter==1)
            else->n.status==(if(filter>=3)filter-2 else 0) && (filter!=1 || n.favorite) && (filter!=2 || n.pinned)
                && (folder.isEmpty() || n.folder==folder)
        }}
        when{
            tab!=0->rows.sortedBy{it.due}
            sort==1->rows.sortedBy{it.title.lowercase()}.sortedByDescending{it.pinned}
            sort==2->rows.sortedByDescending{it.created}.sortedByDescending{it.pinned}
            sort==3->{
                val positions=order.withIndex().associate{it.value to it.index}
                rows.sortedBy{positions[it.id]?:Int.MAX_VALUE}.sortedByDescending{it.pinned}
            }
            else->rows
        }
    }
    fun batch(transform:(Note)->Note){picked.forEach{vm.store(transform(it))};selected=emptySet()}
    BackHandler(media || selected.isNotEmpty() || query.isNotEmpty() || filter!=0){
        when{media->media=false;selected.isNotEmpty()->selected=emptySet();query.isNotEmpty()->vm.query.value="";else->filter=0}
    }
    Column(Modifier.fillMaxSize().padding(horizontal=18.dp)){
        Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.padding(top=10.dp)){
            Box(Modifier.weight(1f)){Heading(if(media)tr("Вложения","Files") else title)}
            if(media)Tool(Icons.Default.Close,tr("Закрыть","Close")){media=false}
            else{
                Tool(if(grid)Icons.AutoMirrored.Filled.List else Icons.Default.Menu,tr("Сетка или список","Grid or list"),toggle)
                Box{
                    Tool(Icons.Default.MoreVert,tr("Ещё","More")){menu=true}
                    DropdownMenu(menu,{menu=false}){
                        DropdownMenuItem({Text(tr("Все вложения","All attachments"))},{menu=false;media=true})
                        DropdownMenuItem({Text(tr("Создать список","New checklist"))},{menu=false;vm.open(Note(body="- [ ] "))})
                        listOf("photo" to tr("Снять фото","Take photo"),"video" to tr("Снять видео","Record video"),
                            "voice" to tr("Голосовая заметка","Voice note"),"file" to tr("Прикрепить файл","Attach file"),
                            "draw" to tr("Рисунок","Drawing"),"remind" to tr("Напоминание","Reminder")).forEach{(kind,name)->
                            DropdownMenuItem({Text(name)},{menu=false
                                val reminder=kind=="remind"
                                vm.open(Note(due=if(reminder)System.currentTimeMillis()+3600000 else 0),reminder,kind)
                            })
                        }
                        HorizontalDivider()
                        if(tab==0)listOf(tr("По изменению","Modified"),tr("По названию","Title"),tr("По созданию","Created"),tr("Вручную","Manual order")).forEachIndexed{i,t->
                            DropdownMenuItem({Text(if(i==sort)"✓  $t" else t)},{menu=false;sort=i;prefs.edit { putInt("sort", i) }})
                        }
                    }
                }
            }
        }
        if(media){ MediaLibrary(notes.filter{it.status!=2}){vm.open(it)};return@Column }
        setup()
        Spacer(Modifier.height(12.dp))
        TextField(query,{vm.query.value=it;selected=emptySet()},Modifier.fillMaxWidth(),singleLine=true,
            leadingIcon={Icon(Icons.Default.Search,null)},placeholder={Text(tr("Поиск по заметкам","Search notes"))},
            trailingIcon={if(query.isNotEmpty())Tool(Icons.Default.Close,tr("Очистить","Clear")){vm.query.value=""}},
            shape=RoundedCornerShape(18.dp),colors=TextFieldDefaults.colors(
                focusedIndicatorColor=Color.Transparent,unfocusedIndicatorColor=Color.Transparent,
                focusedContainerColor=MaterialTheme.colorScheme.surface,unfocusedContainerColor=MaterialTheme.colorScheme.surface))
        Spacer(Modifier.height(6.dp))
        if(tab!=1)Choices(if(tab==0)labels else listOf(tr("Предстоящие","Upcoming"),tr("Готово","Completed")),filter){
            filter=it;selected=emptySet();folder=""
        }
        val folders=remember(notes){listOf("")+notes.map{it.folder}.filter{it.isNotBlank()}.distinct().sorted()}
        if(tab==0 && folders.size>1)Choices(folders.map{it.ifEmpty{tr("Все папки","All folders")}},folders.indexOf(folder)){folder=folders[it];selected=emptySet()}
        if(selected.isNotEmpty()){
            Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically){
                Tool(Icons.Default.Close,tr("Отменить","Cancel")){selected=emptySet()}
                Text(picked.size.toString())
                TextButton({batch{it.copy(status=0)}}){Text(tr("Вернуть","Restore"))}
                TextButton({batch{it.copy(status=1)}}){Text(tr("В архив","Archive"))}
                Tool(Icons.Default.Delete,tr("Удалить","Delete")){if(filter==4)confirm=true else batch{it.copy(status=2)}}
                ExportPanel(picked)
            }
        }
        if(confirm)AlertDialog({confirm=false},title={Text(tr("Удалить навсегда?","Delete permanently?"))},
            confirmButton={TextButton({picked.filter{it.status==2}.forEach(vm::purge);selected=emptySet();confirm=false}){Text(tr("Удалить","Delete"))}},
            dismissButton={TextButton({confirm=false}){Text(tr("Отмена","Cancel"))}})
        if(shown.isEmpty())Column(Modifier.fillMaxWidth().padding(top=88.dp),horizontalAlignment=Alignment.CenterHorizontally){
            Icon(Icons.Default.Edit,null,Modifier.size(52.dp).background(MaterialTheme.colorScheme.primary.copy(.09f),RoundedCornerShape(18.dp)).padding(13.dp),tint=MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(18.dp))
            Text(if(query.isNotBlank())tr("Ничего не найдено","No matches") else if(tab==0 && filter==0)tr("С чего начнём?","What’s on your mind?") else tr("Здесь пока пусто","Nothing here yet"),style=MaterialTheme.typography.titleLarge)
            if(tab==0 && filter==0 && query.isBlank())TextButton({vm.open(Note())}){Text(tr("Написать первую заметку","Write your first note"))}
        }
        LazyVerticalStaggeredGrid(if(grid)StaggeredGridCells.Adaptive(148.dp) else StaggeredGridCells.Fixed(1),
            state=state,horizontalArrangement=Arrangement.spacedBy(12.dp),verticalItemSpacing=12.dp,contentPadding=PaddingValues(top=10.dp,bottom=100.dp)){
            items(shown,key={it.id}){n->
                fun select(){selected=if(n.id in selected)selected-n.id else selected+n.id}
                val tint=palette.getOrNull(n.color)?:Color.Transparent
                Column(Modifier.fillMaxWidth().zIndex(if(moving==n.id)1f else 0f)
                    .graphicsLayer{
                        if(moving==n.id){translationX=shift.x;translationY=shift.y;alpha=.84f}
                        else{translationX=0f;translationY=0f;alpha=1f}
                    }.background(MaterialTheme.colorScheme.surface,RoundedCornerShape(21.dp))
                    .background(if(n.id in selected)MaterialTheme.colorScheme.primary.copy(.28f) else tint,RoundedCornerShape(21.dp))
                    .combinedClickable(onLongClick={select()}){if(selected.isEmpty())vm.open(n) else select()}.padding(16.dp),
                    verticalArrangement=Arrangement.spacedBy(7.dp)){
                    if(tab==0 && sort==3){
                        Icon(Icons.Default.Menu,null,Modifier.fillMaxWidth().height(40.dp)
                            .semantics{contentDescription=tr("Перетащить","Drag to reorder")}
                            .pointerInput(shown,n.id){
                                detectDragGestures(onDragStart={moving=n.id;shift=Offset.Zero},
                                    onDragCancel={moving=null;shift=Offset.Zero},
                                    onDragEnd={
                                        val visible=state.layoutInfo.visibleItemsInfo
                                        val origin=visible.firstOrNull{it.key==n.id}
                                        if(origin!=null){
                                            val x=origin.offset.x+origin.size.width/2+shift.x
                                            val y=origin.offset.y+34.dp.toPx()+shift.y
                                            val target=visible.firstOrNull{
                                                x>=it.offset.x && x<it.offset.x+it.size.width &&
                                                y>=it.offset.y && y<it.offset.y+it.size.height
                                            }?.key
                                            if(target!=null && target!=n.id && shown.any{it.id==target && it.pinned==n.pinned}){
                                                val ids=(order+notes.map{it.id}).distinct().toMutableList()
                                                val to=ids.indexOf(target)
                                                ids.remove(n.id)
                                                ids.add(to,n.id)
                                                order=ids
                                                prefs.edit { putString("order", ids.joinToString(",")) }
                                            }
                                        }
                                        shift=Offset.Zero;moving=null
                                    }){event,delta->event.consume();shift+=delta}
                            },tint=MaterialTheme.colorScheme.primary)
                    }
                    if(n.pinned||n.favorite)Text((if(n.pinned)"↑  " else "")+(if(n.favorite)"★" else ""),color=MaterialTheme.colorScheme.primary)
                    if(n.media!="[]" && n.media.isNotBlank())MediaPreview(n.media)
                    if(n.title.isNotBlank())Text(n.title,fontWeight=FontWeight.SemiBold,fontSize=18.sp,maxLines=3,overflow=TextOverflow.Ellipsis)
                    if(n.body.isNotBlank())Text(n.body.take(600).replace("- [ ] ","○  ").replace("- [x] ","✓  "),maxLines=8,overflow=TextOverflow.Ellipsis)
                    if(n.tags.isNotEmpty()||n.folder.isNotEmpty())Text((n.folder+"  "+n.tags).trim(),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
                    Text((if(n.done)"✓ " else "")+stamp(n.due.takeIf{it>0}?:n.modified),style=MaterialTheme.typography.labelSmall,
                        color=if(n.due>0)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
val palette=listOf(Color.Transparent,Color(0x32ffb231),Color(0x3025bd92),Color(0x304876ff),Color(0x32f56881))
