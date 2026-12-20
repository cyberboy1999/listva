package dev.listva

import android.app.Application
import android.net.Uri
import org.json.JSONArray
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.*
import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class MainActivity:ComponentActivity(){
    private val model by viewModels<Library>()
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if(savedInstanceState==null) route(intent)
        setContent { App(model) }
    }
    override fun onNewIntent(intent:Intent){ super.onNewIntent(intent); route(intent) }
    private fun route(i:Intent){
        when {
            i.action in setOf(Intent.ACTION_SEND,Intent.ACTION_SEND_MULTIPLE) -> runCatching {
                val text=i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
                val files=if(i.action==Intent.ACTION_SEND_MULTIPLE)
                    i.getParcelableArrayListExtra(Intent.EXTRA_STREAM,Uri::class.java).orEmpty()
                    else listOfNotNull(i.getParcelableExtra(Intent.EXTRA_STREAM,Uri::class.java))
                require(files.size<=32 && files.all{it.scheme=="content" && it.authority!="$packageName.files"})
                require(files.isNotEmpty() || text.isNotEmpty())
                model.incoming=Incoming(text,files)
            }.onFailure {model.importError=true}
            i.getBooleanExtra("new",false) -> model.open(Note())
            else -> i.getStringExtra("id")?.let(model::load)
        }
    }
    override fun onResume(){super.onResume();restoreAlarms(this)}
}

data class Incoming(val text:String,val files:List<Uri>)

@OptIn(ExperimentalCoroutinesApi::class)
class Library(val app:Application):AndroidViewModel(app){
    private val dao=db(app).dao()
    val query=MutableStateFlow("")
    val rows=query.map(::tokens).distinctUntilChanged().flatMapLatest{
        if(it.isEmpty()) dao.watch() else dao.search(it)
    }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(5000),emptyList())
    var incoming by mutableStateOf<Incoming?>(null)
    var importing by mutableStateOf(false)
    var importError by mutableStateOf(false)
    fun accept(item:Incoming){
        incoming=null
        importing=true
        viewModelScope.launch {
            try {
                val note=withContext(Dispatchers.IO){
                    val attachments=item.files.map{ingest(app,it){}.json()}
                    Note(body=item.text,media=JSONArray(attachments).toString()).also{it.validateSize()}
                }
                open(note,true)
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){importError=true}
            finally{importing=false}
        }
    }
    var draft by mutableStateOf<Note?>(null)
    var error by mutableStateOf(false)
    private var revision:String?=null
    private var original:Note?=null
    private val pending=java.util.concurrent.ConcurrentHashMap<String,Note>()
    private val failedWrites = linkedMapOf<String, Note>() // Accessed only by the save worker.
    private val undo=ArrayDeque<Note>()
    private val redo=ArrayDeque<Note>()
    private val queue=Channel<suspend ()->Unit>(Channel.UNLIMITED)
    init {
        CoroutineScope(Dispatchers.IO).launch {
            for(job in queue) try {job()} catch(e:Exception){ withContext(Dispatchers.Main){error=true} }
        }
    }
    override fun onCleared(){queue.close()}
    fun load(id:String){viewModelScope.launch{dao.get(id)?.let{ open(it) }}}
    var quick=""
    fun open(n:Note,save:Boolean=false,action:String=""){
        quick=action
        original=n
        revision=null
        undo.clear();redo.clear()
        draft=n
        if(save) store(n)
    }
    fun close(){ draft=null }
    fun edit(n:Note){
        val prev=draft ?: return
        if(prev==n || prev.id!=n.id)return
        undo.addLast(prev)
        while(undo.size>80 || undo.size>1 && undo.sumOf{it.body.length.toLong()+it.title.length+it.media.length}>4000000)undo.removeFirst()
        redo.clear()
        applyEdit(n)
    }
    fun backEdit(forward:Boolean){
        val source=if(forward)redo else undo
        val target=if(forward)undo else redo
        if(source.isEmpty())return
        target.addLast(draft?:return)
        applyEdit(source.removeLast())
    }
    private fun applyEdit(n:Note){
        val start=original?:return
        val history=revision ?: (if(start.body.isBlank() && start.title.isBlank() && start.media=="[]") start.history else
            Json.encodeToString((listOf(start.copy(history="[]"))+versions(start)).take(15))).also{revision=it}
        draft=runCatching { n.copy(history=history,modified=System.currentTimeMillis()).fitForStorage() }.getOrElse { error=true; return }
        store(draft!!)
    }
    fun store(n:Note){
        if(pending.put(n.id,n)!=null)return
        queue.trySend {
            val latest=pending.remove(n.id)?:return@trySend
            persist(latest)
        }
    }

    private suspend fun persist(note: Note) {
        try {
            val previous = dao.get(note.id)
            dao.put(note)
            failedWrites.remove(note.id)
            if (previous?.due != note.due || previous.done != note.done ||
                previous.status != note.status || previous.repeatRule != note.repeatRule) {
                schedule(app, note)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failedWrites[note.id] = note
            withContext(Dispatchers.Main) { error = true }
        }
    }

    fun retrySave() {
        error = false
        queue.trySend {
            for (note in failedWrites.values.toList()) {
                // A newer edit queued during retry owns the next write.
                if (!pending.containsKey(note.id)) persist(note)
            }
        }
    }

    fun purge(n: Note) {
        queue.trySend {
            dao.remove(n.id)
            failedWrites.remove(n.id)
            schedule(app, n.copy(status = 2))
        }
    }
}
fun versions(n:Note):List<Note> = runCatching {Json.decodeFromString<List<Note>>(n.history)}.getOrDefault(emptyList())

@Composable
fun App(vm:Library){
    val ctx=LocalContext.current
    val prefs=remember{ctx.getSharedPreferences("ui",0)}
    var theme by remember{mutableIntStateOf(prefs.getInt("theme",0))}
    var grid by remember{mutableStateOf(prefs.getBoolean("grid",true))}
    var scale by remember{mutableFloatStateOf(prefs.getFloat("scale",1f))}
    var accent by remember{mutableIntStateOf(prefs.getInt("accent",0))}
    val dark=theme>=2 || theme==0 && isSystemInDarkTheme()
    val primary=if(dark)listOf(0xffffb683,0xff89dbc2,0xffb7bcff) else listOf(0xff9e4611,0xff166554,0xff4a4b9e)
    val colors=if(accent==3) {
        if(dark)dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    }else if(dark)darkColorScheme(primary=Color(primary[accent]),onPrimary=Color.Black,
        surface=Color(0xff202022),onSurface=Color(0xfff5f2ee),background=Color(0xff141416),
        primaryContainer=Color(0xff393637),onPrimaryContainer=Color.White)
    else lightColorScheme(primary=Color(primary[accent]),surface=Color(0xfffffefc),background=Color(0xfff5f4f0),
        onSurface=Color(0xff242423),primaryContainer=Color(0xffffe3cb),onPrimaryContainer=Color(0xff482306))
    val density=LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density,density.fontScale*scale)){
        val base=if(theme==3)colors.copy(background=Color.Black,surface=Color(0xff101010)) else colors
        val tinted=androidx.compose.ui.graphics.lerp(base.surface,base.primary,.14f)
        MaterialTheme(colorScheme=if(accent==3)base else base.copy(secondaryContainer=tinted,onSecondaryContainer=base.onSurface,
            surfaceVariant=tinted,secondary=base.primary,surfaceContainerHighest=tinted,surfaceContainerHigh=base.surface)){
            SideEffect { WindowCompatHelper(ctx as MainActivity,dark) }
            LockGate {
                var tab by rememberSaveable{mutableIntStateOf(0)}
                var notificationDiagnostics by rememberSaveable { mutableStateOf(false) }
                var reminderSetup by rememberSaveable {
                    val install = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.PackageInfoFlags.of(0))
                    mutableStateOf(install.firstInstallTime == install.lastUpdateTime &&
                        !prefs.getBoolean("reminder_setup_seen", false))
                }
                val labels=listOf(tr("Заметки","Notes"),tr("Сегодня","Today"),tr("Задачи","Tasks"),tr("Календарь","Calendar"),tr("Настройки","Settings"))
                val icons=listOf(Icons.Default.Edit,Icons.Default.CheckCircle,Icons.Default.Notifications,Icons.Default.DateRange,Icons.Default.Settings)
                val notes by vm.rows.collectAsState()
                val draft=vm.draft
                BackHandler(draft!=null || tab!=0){if(draft!=null)vm.close() else tab=0}
                Scaffold(Modifier.imePadding(),bottomBar={
                    if(draft==null) NavigationBar(containerColor=MaterialTheme.colorScheme.surface){
                        labels.forEachIndexed{i,label->NavigationBarItem(tab==i,{tab=i;vm.query.value=""},
                            {Icon(icons[i],label)},label={Text(label,fontSize=10.sp,maxLines=1)},alwaysShowLabel=true,
                            colors=NavigationBarItemDefaults.colors(indicatorColor=colors.primary.copy(alpha=.12f),selectedIconColor=colors.primary))}
                    }
                },floatingActionButton={
                    if(draft==null && tab<3) FloatingActionButton({
                        vm.open(Note(due=if(tab==0)0L else System.currentTimeMillis()+3600000),tab!=0,if(tab==0)"" else "remind")
                    },containerColor=colors.primary,contentColor=colors.onPrimary){Icon(Icons.Default.Add,tr("Создать","Create"))}
                }){padding->
                    Box(Modifier.padding(padding).fillMaxSize()){
                        if(draft!=null)key(draft.id){Editor(vm,draft)}
                        else when(tab){
                            3->CalendarPanel(notes){vm.open(it,notes.none{row->row.id==it.id})}
                            4->Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                                Heading(labels[4])
                                Text(tr("Оформление","Appearance"),style=MaterialTheme.typography.titleLarge)
                                Choices(listOf(tr("Система","System"),tr("Светлая","Light"),tr("Тёмная","Dark"),"AMOLED"),theme){
                                    theme=it;prefs.edit().putInt("theme",it).apply();refreshWidgets(ctx)
                                }
                                Choices(listOf(tr("Медь","Copper"),tr("Мята","Mint"),tr("Ирис","Iris"),"Material You"),accent){
                                    accent=it;prefs.edit().putInt("accent",it).apply()
                                }
                                val textSizeLabel = tr("Размер текста", "Text size")
                                val textSizeValue = "${(scale * 100).toInt()}%"
                                Text("$textSizeLabel  $textSizeValue", Modifier.clearAndSetSemantics {})
                                Slider(
                                    value = scale,
                                    onValueChange = { scale = it },
                                    modifier = Modifier.semantics {
                                        contentDescription = textSizeLabel
                                        stateDescription = textSizeValue
                                    },
                                    valueRange = .9f..1.35f,
                                    onValueChangeFinished = { prefs.edit().putFloat("scale", scale).apply() }
                                )
                                HorizontalDivider()
                                TextButton({ notificationDiagnostics = true }) {
                                    Text(tr("Диагностика напоминаний", "Reminder diagnostics"))
                                }
                                LockSettings()
                                VaultPanel()
                                HorizontalDivider()
                                StoragePanel()
                                BackupPanel()
                                Text("Listva  ${BuildConfig.VERSION_NAME}")
                            }
                            else -> LibraryScreen(vm, notes, labels[tab], tab, grid, setup = {
                                if (tab == 0 && reminderSetup) {
                                    LaunchedEffect(Unit) {
                                        prefs.edit().putBoolean("reminder_setup_seen", true).apply()
                                    }
                                    Card(Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(tr("Настройка напоминаний", "Reminder setup"), style = MaterialTheme.typography.titleMedium)
                                            Text(tr("Можно проверить уведомления сейчас или позже в настройках.",
                                                "Check notifications now or later in Settings."))
                                            Row {
                                                TextButton({
                                                    reminderSetup = false
                                                    notificationDiagnostics = true
                                                }) { Text(tr("Настроить", "Set up")) }
                                                TextButton({ reminderSetup = false }) { Text(tr("Пропустить", "Skip")) }
                                            }
                                        }
                                    }
                                }
                            }) { grid = !grid; prefs.edit().putBoolean("grid", grid).apply() }
                        }
                    }
                }
                if (notificationDiagnostics) Diagnostics { notificationDiagnostics = false }
                vm.incoming?.let{item->
                    AlertDialog({vm.incoming=null},title={Text(tr("Создать заметку?","Create note?"))},
                        text={Text(tr("Вложений","Attachments")+" · "+item.files.size+"\n"+item.text.take(160))},
                        confirmButton={TextButton({vm.accept(item)},enabled=!vm.importing){Text(tr("Сохранить","Save"))}},
                        dismissButton={TextButton({vm.incoming=null}){Text(tr("Отмена","Cancel"))}})
                }
                if (vm.importing) AlertDialog(
                    onDismissRequest = {},
                    title = { Text(tr("Импорт заметки", "Importing note")) },
                    text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
                    confirmButton = {}
                )
                if(vm.importError)AlertDialog({vm.importError=false},title={Text(tr("Не удалось импортировать","Import failed"))},
                    text={Text(tr("Проверьте доступ к файлам и свободное место.","Check file access and free space."))},
                    confirmButton={TextButton({vm.importError=false}){Text("OK")}})
                if(vm.error)AlertDialog(onDismissRequest={},title={Text(tr("Ошибка сохранения","Save failed"))},
                    text={Text(tr("Проверьте свободное место. Последние изменения могли не сохраниться.","Check free space. Recent changes may be lost."))},
                    confirmButton={TextButton({vm.retrySave()}){Text(tr("Повторить","Retry"))}})
            }
        }
    }
}
private fun WindowCompatHelper(a:MainActivity,dark:Boolean){
    androidx.core.view.WindowCompat.getInsetsController(a.window,a.window.decorView).apply{
        isAppearanceLightStatusBars=!dark
        isAppearanceLightNavigationBars=!dark
    }
}
@Composable fun Choices(items:List<String>,selected:Int,choose:(Int)->Unit){
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
        items.forEachIndexed{i,t->FilterChip(i==selected,{choose(i)},{Text(t)},shape=RoundedCornerShape(24.dp),border=null,colors=FilterChipDefaults.filterChipColors(containerColor=MaterialTheme.colorScheme.surface,selectedContainerColor=MaterialTheme.colorScheme.primary.copy(.14f),selectedLabelColor=MaterialTheme.colorScheme.primary))}
    }
}
