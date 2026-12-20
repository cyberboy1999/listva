package dev.listva

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.security.MessageDigest
import java.util.UUID

private val digestPattern = Regex("[0-9a-f]{64}")
// Keep in-flight imports, open drafts, undo stacks and restored files alive until process exit.
private val pinnedFiles=hashSetOf<String>()
internal fun retainMedia(hash:String) {
    synchronized(pinnedFiles) { pinnedFiles.add(hash) }
}
internal data class Attachment(
    val hash:String, val name:String, val type:String, val size:Long,
    val caption:String="", val id:String=UUID.randomUUID().toString(),
    val after:Int?=null
) {
    fun json() = JSONObject().put("hash",hash).put("name",name).put("type",type)
        .put("size",size).put("caption",caption).put("id",id).put("after",after)
    fun file(c:Context) = File(c.filesDir,"media/$hash")
    val kind get() = type.substringBefore('/')
}
internal fun attachments(raw:String):List<Attachment> = runCatching {
    val a = JSONArray(raw.ifBlank { "[]" })
    List(a.length()) { i ->
        val j = a.getJSONObject(i)
        Attachment(j.getString("hash").also { require(it.matches(digestPattern));retainMedia(it) },
            j.getString("name"),j.getString("type"),j.getLong("size"),j.optString("caption"),j.getString("id"),
            j.optInt("after",-1).takeIf { it>=0 })
    }
}.getOrDefault(emptyList())

fun mediaNames(media:String) = attachments(media).joinToString(" ") { "${it.name} ${it.caption} ${it.type}" }

internal fun File.uri(c:Context):Uri = FileProvider.getUriForFile(c,c.packageName+".files",this)
private fun Context.warn(s:String) = Toast.makeText(this,s,Toast.LENGTH_LONG).show()
internal fun Context.temp(suffix:String) = File.createTempFile("in-",suffix,File(cacheDir,"capture").apply { mkdirs() })
private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }
private suspend fun transfer(input:InputStream,output:OutputStream?,dir:File?,progress:(Long)->Unit = {}):Pair<String,Long> {
    val md=MessageDigest.getInstance("SHA-256")
    var n=0L
    val buffer=ByteArray(256*1024)
    while(true) {
        currentCoroutineContext().ensureActive()
        val k=input.read(buffer)
        if(k<0) break
        if(n % (4*1024*1024) < k) {
            if(dir!=null && dir.usableSpace < 12*1024*1024) throw IOException("Space")
            progress(n)
        }
        output?.write(buffer,0,k)
        md.update(buffer,0,k)
        n+=k
    }
    return md.hex() to n
}
internal suspend fun ingest(c:Context,u:Uri,progress:(Long)->Unit):Attachment {
    val cr=c.contentResolver
    val name=cr.query(u,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
        if(it.moveToFirst()) it.getString(0) else null
    } ?: "File"
    val mime=cr.getType(u) ?: "application/octet-stream"
    val dir=File(c.filesDir,"media").apply { mkdirs() }
    val tmp=File.createTempFile("import-",".part",dir)
    try {
        val (hash,size)=requireNotNull(cr.openInputStream(u)).use { input ->
            tmp.outputStream().use { out -> transfer(input,out,dir,progress).also { out.fd.sync() } }
        }
        require(size>0 || mime.startsWith("text/"))
        retainMedia(hash)
        val file=File(dir,hash)
        if(!file.exists() || file.length()!=size || file.inputStream().use { transfer(it,null,null).first }!=hash)
            check(tmp.renameTo(file))
        return Attachment(hash,name,mime,size)
    } finally { tmp.delete() }
}

// Bound working memory independently of the original resolution. The source remains untouched.
internal fun decodePhoto(c:Context,a:Attachment):Bitmap {
    val source=ImageDecoder.createSource(a.file(c))
    return ImageDecoder.decodeBitmap(source) { decoder,info,_ ->
        decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
        val ratio=maxOf(info.size.width,info.size.height)/1920f
        if(ratio>1) decoder.setTargetSize((info.size.width/ratio).toInt().coerceAtLeast(1),
            (info.size.height/ratio).toInt().coerceAtLeast(1))
    }
}

private suspend fun imageCopy(c:Context,a:Attachment,square:Boolean,degrees:Float):Attachment {
    val bitmap=decodePhoto(c,a)
    val side=minOf(bitmap.width,bitmap.height)
    val w=if(square) side else bitmap.width
    val h=if(square) side else bitmap.height
    val out=Bitmap.createBitmap(bitmap,(bitmap.width-w)/2,(bitmap.height-h)/2,w,h,
        Matrix().apply { setRotate(degrees) },true)
    val tmp=c.temp(".jpg")
    try {
        tmp.outputStream().use { check(out.compress(Bitmap.CompressFormat.JPEG,85,it)) }
        return ingest(c,tmp.uri(c)){}.copy(name=a.name.substringBeforeLast('.')+"-85.jpg")
    } finally {
        tmp.delete()
        if(out!==bitmap) out.recycle()
        bitmap.recycle()
    }
}
private fun Context.external(a:Attachment,share:Boolean) {
    runCatching {
        val u=a.file(this).uri(this)
        val action=if(share) Intent(Intent.ACTION_SEND).setType(a.type).putExtra(Intent.EXTRA_STREAM,u)
            else Intent(Intent.ACTION_VIEW).setDataAndType(u,a.type)
        startActivity(Intent.createChooser(action.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),a.name))
    }.onFailure { warn(tr("Не удалось открыть файл","Unable to open file")) }
}

@Composable
fun MediaPanel(media:String,onChange:(String)->Unit) {
    AttachmentPanel(media,null,onChange=onChange)
}

@Composable
internal fun AttachmentPanel(media:String,blocks:BlockLayout?,quick:()->String={""},onChange:(String)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val list by rememberUpdatedState(remember(media){attachments(media)})
    if(list.isEmpty() && media.isNotBlank() && media.trim()!="[]") {
        Text(tr("Не удалось прочитать список вложений","Cannot read attachment metadata"),
            color=MaterialTheme.colorScheme.error)
        return
    }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val cutoff=System.currentTimeMillis()-86_400_000L
            File(c.filesDir,"media").listFiles { f -> f.name.startsWith("import-") && f.name.endsWith(".part") }
                ?.filter { it.lastModified() in 1 until cutoff }?.forEach { it.delete() }
            File(c.cacheDir,"capture").listFiles { f -> f.name.startsWith("in-") }
                ?.filter { it.lastModified() in 1 until cutoff }?.forEach { it.delete() }
        }
    }
    val change by rememberUpdatedState(onChange)
    fun save(items:List<Attachment>) = change(JSONArray(items.map { it.json() }).toString())
    var active by remember { mutableStateOf<Attachment?>(null) }
    var rename by remember { mutableStateOf<Attachment?>(null) }
    var removing by remember { mutableStateOf<Attachment?>(null) }
    var target by rememberSaveable { mutableStateOf<String?>(null) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var task by remember { mutableStateOf<Job?>(null) }
    var bytes by remember { mutableLongStateOf(0L) }
    var recording by remember { mutableStateOf(false) }
    var drawing by remember { mutableStateOf(false) }
    var attachmentMenu by remember { mutableStateOf(false) }
    var base by remember { mutableStateOf<Attachment?>(null) }
    fun work(block:suspend ()->Unit) {
        if(task!=null) return
        bytes=0
        task=scope.launch(start=CoroutineStart.LAZY) {
            try { block() }
            catch(e:CancellationException){ throw e }
            catch(_:Exception){ c.warn(tr("Проверьте доступ к файлу и свободное место","Check file access and available storage")) }
            finally { task=null }
        }
        task?.start()
    }
    fun add(uris:List<Uri>,source:File?=null) {
        if(uris.isEmpty()) return
        work {
            try {
                var latest=list
                for(u in uris) {
                    val item=withContext(Dispatchers.IO){ ingest(c,u){ bytes=it } }
                    latest=latest+item
                    save(latest)
                }
            } finally { source?.delete() }
        }
    }
    fun captured(ok:Boolean) {
        val f=pending?.let { File(c.cacheDir,"capture/$it") } ?: return
        pending=null
        if (ok && f.length() > 0) {
            add(listOf(f.uri(c)), f)
        } else {
            f.delete()
            if (ok) c.warn(tr("Камера не сохранила файл. Повторите съёмку или выберите файл из галереи.",
                "The camera did not save a file. Try again or select it from the gallery."))
        }
    }
    val photo=rememberLauncherForActivityResult(CaptureToFile(false)){ captured(it) }
    val video=rememberLauncherForActivityResult(CaptureToFile(true)){ captured(it) }
    val gallery=rememberLauncherForActivityResult(PickMultipleVisualMedia()){ add(it) }
    val docs=rememberLauncherForActivityResult(OpenMultipleDocuments()){ add(it) }
    val mic=rememberLauncherForActivityResult(RequestPermission()){
        if(it) recording=true else c.warn(tr("Нужен доступ к микрофону","Microphone permission required"))
    }
    val notifyQuick=rememberLauncherForActivityResult(RequestPermission()){restoreAlarms(c)}
    LaunchedEffect(Unit){
        runCatching {
            when(val action=quick()){
                "voice"->mic.launch(android.Manifest.permission.RECORD_AUDIO)
                "draw"->drawing=true
                "file"->docs.launch(arrayOf("*/*"))
                "remind"->if(c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)
                    notifyQuick.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                "photo","video"->{
                    val movie=action=="video"
                    val f=c.temp(if(movie) ".mp4" else ".jpg")
                    pending=f.name
                    if(movie)video.launch(f.uri(c)) else photo.launch(f.uri(c))
                }
            }
        }.onFailure{c.warn(tr("Не удалось открыть инструмент","Could not open tool"))}
    }
    val export=rememberLauncherForActivityResult(CreateDocument("*/*")){ u ->
        val a=list.find { it.id==target }
        if(u!=null && a!=null) work {
            withContext(Dispatchers.IO) {
                val result=a.file(c).inputStream().use { input ->
                    requireNotNull(c.contentResolver.openOutputStream(u,"wt")).use { out ->
                        transfer(input,out,null){ bytes=it }
                    }
                }
                check(result.first==a.hash)
            }
            c.warn(tr("Файл сохранён","File saved"))
        }
    }
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        if(task!=null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick={task?.cancel()}){ Text(tr("Отмена","Cancel")+" · "+Formatter.formatFileSize(c,bytes)) }
        } else if(recording) {
            VoiceCapture({ recording=false }) { f -> recording=false; add(listOf(f.uri(c)),f) }
        } else {
            Box {
                TextButton({ attachmentMenu = true }) { Text(tr("＋ Вложение", "＋ Attachment")) }
                DropdownMenu(attachmentMenu, { attachmentMenu = false }) {
                    @Composable fun action(label: String, run: () -> Unit) {
                        DropdownMenuItem(text = { Text(label) }, onClick = {
                            attachmentMenu = false
                            run()
                        })
                    }
                    fun launchSafe(block:()->Unit) {
                        runCatching(block).onFailure { c.warn(tr("Нет подходящего приложения","No compatible app found")) }
                    }
                    action(tr("Галерея","Gallery")) { launchSafe { gallery.launch(PickVisualMediaRequest(PickVisualMedia.ImageAndVideo)) } }
                    action(tr("Файлы","Files")) { launchSafe { docs.launch(arrayOf("*/*")) } }
                    action(tr("Диктофон","Record")) { mic.launch(android.Manifest.permission.RECORD_AUDIO) }
                    action(tr("Рисунок","Draw")) { base=null; drawing=true }
                    if(list.any { it.kind=="image" }) {
                        action(tr("Фото в PDF","Photos to PDF")) {
                            val photos=list.filter { it.kind=="image" }
                            work {
                                val pdf=withContext(Dispatchers.IO){ photosPdf(c,photos) }
                                save(list+pdf)
                            }
                        }
                    }
                    for(movie in listOf(false,true)) {
                        action(if(movie) tr("Видео","Video") else tr("Камера","Camera")) {
                            launchSafe {
                                val f=c.temp(if(movie) ".mp4" else ".jpg")
                                pending=f.name
                                if(movie) video.launch(f.uri(c)) else photo.launch(f.uri(c))
                            }
                        }
                    }
                }
            }
        }
        list.forEachIndexed { i,a ->
            blocks?.TextBefore(i,task==null && !recording)
            key(a.id) {
            var menu by remember { mutableStateOf(false) }
            fun open() {
                if(!a.file(c).isFile) c.warn(tr("Файл отсутствует","Missing file"))
                else if(a.kind in setOf("image","audio","video","text") || a.type=="application/pdf") active=a
                else c.external(a,false)
            }
            Surface(shape=RoundedCornerShape(16.dp),color=MaterialTheme.colorScheme.surfaceVariant) {
                Row(Modifier.fillMaxWidth().clickable(enabled=task==null){ open() }.padding(8.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    Preview(a)
                    Column(Modifier.weight(1f)) {
                        Text(a.name,maxLines=2,overflow=TextOverflow.Ellipsis)
                        Text(a.type+" · "+Formatter.formatFileSize(c,a.size),style=MaterialTheme.typography.labelSmall)
                        if(a.caption.isNotBlank()) Text(a.caption,style=MaterialTheme.typography.bodySmall)
                    }
                    Box {
                        val actions = tr("Действия с вложением: ${a.name}", "Attachment actions: ${a.name}")
                        IconButton(
                            onClick = { menu = true },
                            modifier = Modifier.semantics { contentDescription = actions },
                            enabled = task == null
                        ) {
                            Text("•••", Modifier.clearAndSetSemantics {})
                        }
                        DropdownMenu(menu,{menu=false}){
                            @Composable fun item(title:String,action:()->Unit) {
                                DropdownMenuItem({Text(title)},{menu=false;action()})
                            }
                            item(tr("Название и подпись","Name and caption")){ rename=a }
                            if(a.kind=="image") item(tr("Рисунок и коррекция","Draw and adjust")){ base=a;drawing=true }
                            fun move(to:Int) = save(list.toMutableList().apply {
                                this[i]=list[to].copy(after=list[i].after)
                                this[to]=a.copy(after=list[to].after)
                            })
                            if(blocks==null) {
                                if(i>0) item(tr("Выше","Move up")){move(i-1)}
                                if(i<list.lastIndex) item(tr("Ниже","Move down")){move(i+1)}
                            } else {
                                val index=blocks.fileIndex(i)
                                if(index>0) item(tr("Выше","Move up")){blocks.move(index,-1)}
                                if(index<blocks.lastIndex) item(tr("Ниже","Move down")){blocks.move(index,1)}
                                item(tr("Текст перед","Text before")){blocks.insert(index)}
                                item(tr("Текст после","Text after")){blocks.insert(index+1)}
                            }
                            item(tr("Открыть в…","Open in…")){ c.external(a,false) }
                            item(tr("Поделиться","Share")){ c.external(a,true) }
                            item(tr("Экспорт","Export")){ target=a.id; export.launch(a.name) }
                            item(tr("Проверить SHA-256","Verify SHA-256")){
                                work {
                                    val hash=withContext(Dispatchers.IO){a.file(c).inputStream().use { transfer(it,null,null){bytes=it}.first }}
                                    c.warn(if(hash==a.hash) tr("Файл цел","Checksum passed") else tr("Файл повреждён","Corrupt file"))
                                }
                            }
                            item(tr("Убрать","Remove")){ removing=a }
                        }
                    }
                }
            }
        } }
        blocks?.TextBefore(list.size,task==null && !recording)
    }
    removing?.let { a ->
        AlertDialog({removing=null},title={Text(tr("Убрать вложение?","Remove attachment?"))},text={Text(a.name)},
            confirmButton={TextButton({save(list-a);removing=null}){Text(tr("Убрать","Remove"))}},
            dismissButton={TextButton({removing=null}){Text(tr("Отмена","Cancel"))}})
    }
    rename?.let { a ->
        var name by remember { mutableStateOf(a.name) }
        var caption by remember { mutableStateOf(a.caption) }
        AlertDialog({rename=null},title={Text(tr("Переименовать вложение","Rename attachment"))},text={ Column {
            OutlinedTextField(name,{name=it},label={Text(tr("Название","Name"))},singleLine=true)
            OutlinedTextField(caption,{caption=it},label={Text(tr("Подпись","Caption"))})
        }},confirmButton={TextButton({
            save(list.map { if(it.id==a.id) a.copy(name=name.trim(),caption=caption) else it });rename=null
        },enabled=name.isNotBlank() && '/' !in name && '\\' !in name){Text(tr("Готово","Done"))}},
            dismissButton={TextButton({rename=null}){Text(tr("Отмена","Cancel"))}})
    }
    if(drawing) Drawing(base,{drawing=false}) { copy ->
        drawing=false
        save(list+copy)
    }
    active?.let { a -> key(a.id) {
        Viewer(a,list,{ active=it }) { square,degrees ->
            active=null
            work {
                val copy=withContext(Dispatchers.IO){ imageCopy(c,a,square,degrees) }
                save(list+copy)
            }
        }
    } }
}

@Composable
private fun VoiceCapture(cancel:()->Unit,done:(File)->Unit) {
    val c=LocalContext.current
    val owner=LocalLifecycleOwner.current
    var paused by remember { mutableStateOf(false) }
    var ticks by remember { mutableIntStateOf(0) }
    val wave=remember { mutableStateListOf<Int>() }
    var recorder by remember { mutableStateOf<MediaRecorder?>(null) }
    var pending by remember { mutableStateOf<File?>(null) }
    val fail={ c.warn(tr("Не удалось записать звук","Unable to record audio")); cancel() }
    DisposableEffect(owner) {
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_STOP && !paused) {
                runCatching { recorder?.pause(); paused=true }.onFailure { fail() }
            }
        }
        owner.lifecycle.addObserver(observer)
        runCatching {
            val file=c.temp(".m4a")
            pending=file
            val mic=MediaRecorder(c)
            recorder=mic
            mic.setAudioSource(MediaRecorder.AudioSource.MIC)
            mic.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mic.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mic.setAudioEncodingBitRate(128000)
            mic.setAudioSamplingRate(44100)
            mic.setOutputFile(file)
            mic.setOnErrorListener { _,_,_ -> fail() }
            mic.prepare()
            mic.start()
        }.onFailure { fail() }
        onDispose {
            owner.lifecycle.removeObserver(observer)
            runCatching { recorder?.release() }
            pending?.delete()
        }
    }
    LaunchedEffect(Unit) {
        while(isActive) {
            delay(100)
            if(!paused) {
                ticks++
                wave.add(runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0))
                if(wave.size>64) wave.removeAt(0)
            }
        }
    }
    val ink=MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxWidth().height(40.dp)) {
        val step=size.width/64
        wave.forEachIndexed { i,v ->
            val h=1f+v/65536f*size.height
            drawLine(ink,Offset(i*step,center.y-h),Offset(i*step,center.y+h),step*.65f)
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically){
        Text("%d:%02d".format(ticks/600,ticks/10%60))
        TextButton({
            runCatching { if(paused) recorder?.resume() else recorder?.pause(); paused=!paused }.onFailure{fail()}
        }) { Text(if(paused) tr("Продолжить","Resume") else tr("Пауза","Pause")) }
        TextButton({
            runCatching {
                recorder?.stop()
                recorder?.release()
                recorder=null
                val out=requireNotNull(pending)
                pending=null
                done(out)
            }.onFailure{fail()}
        },enabled=ticks>=5){Text(tr("Сохранить","Save"))}
        TextButton(cancel){Text(tr("Отмена","Cancel"))}
    }
}

@Composable
fun MediaPreview(media:String) {
    val items=remember(media){attachments(media)}
    if(items.isEmpty()) return
    Row(Modifier.fillMaxWidth().padding(vertical=4.dp),horizontalArrangement=Arrangement.spacedBy(4.dp),
        verticalAlignment=Alignment.CenterVertically) {
        Preview(items.first())
        Text(if(items.size>1) "+${items.size-1}" else items.first().name,
            style=MaterialTheme.typography.labelSmall,maxLines=2,overflow=TextOverflow.Ellipsis)
    }
}

@Composable
private fun Preview(a:Attachment) {
    val c=LocalContext.current
    val thumb=Modifier.size(60.dp)
    when(a.kind) {
        "image" -> AsyncImage(ImageRequest.Builder(c).data(a.file(c)).size(240).build(),
            a.name,thumb,contentScale=ContentScale.Crop)
        "video","audio" -> {
            val info by produceState<Pair<Bitmap?,Long>?>(null,a.hash) {
                value=withContext(Dispatchers.IO) {
                    runCatching {
                        MediaMetadataRetriever().use {
                            it.setDataSource(a.file(c).absolutePath)
                            val seconds=(it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0)/1000
                            val frame=if(a.kind=="video") it.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,220,220) else null
                            frame to seconds
                        }
                    }.getOrNull()
                }
            }
            Box(thumb.background(Color.Black),contentAlignment=Alignment.Center) {
                info?.first?.let { Image(it.asImageBitmap(),null,thumb,contentScale=ContentScale.Crop) }
                val time=info?.second
                Text(if(time==null) "▶" else "%d:%02d".format(time/60,time%60),Modifier.background(Color(0x88000000)),color=Color.White)
            }
        }
        else -> Text(a.name.substringAfterLast('.',"FILE").take(5).uppercase(),style=MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun Viewer(a:Attachment,list:List<Attachment>,change:(Attachment?)->Unit,copy:(Boolean,Float)->Unit) {
    val c=LocalContext.current
    val file=a.file(c)
    var angle by remember { mutableFloatStateOf(0f) }
    var page by remember { mutableIntStateOf(0) }
    var pages by remember { mutableIntStateOf(1) }
    var error by remember { mutableStateOf(false) }
    Dialog({ change(null) },DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    TextButton({change(null)}) { Text(tr("Закрыть","Close")) }
                    Text(a.name,Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis)
                    TextButton({c.external(a,false)}) { Text(tr("Открыть в…","Open in…")) }
                }
                Box(Modifier.fillMaxWidth().weight(1f),contentAlignment=Alignment.Center) {
                    when {
                        error -> Text(tr("Не удалось показать файл. Попробуйте другое приложение.","Preview failed. Try opening with another app."),
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        a.kind in setOf("video","audio") -> Playback(a){ error=true }
                        a.kind=="text" -> {
                            val body by produceState("",a.hash) {
                                value=withContext(Dispatchers.IO) {
                                    runCatching { file.bufferedReader().use {
                                        val buf=CharArray(128*1024)
                                        val read=it.read(buf).coerceAtLeast(0)
                                        buf.concatToString(0,read)+if(it.read()!=-1) "…" else ""
                                    } }
                                }.getOrElse { error=true; "" }
                            }
                            Text(body,Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp))
                        }
                        else -> {
                            var scale by remember(page){mutableFloatStateOf(1f)}
                            var pan by remember(page){mutableStateOf(Offset.Zero)}
                            val zoom=Modifier.fillMaxSize().pointerInput(page){
                                detectTransformGestures { _,delta,zoom,_ ->
                                    scale=(scale*zoom).coerceIn(1f,6f)
                                    val x=(scale-1)*size.width/2
                                    val y=(scale-1)*size.height/2
                                    pan=Offset((pan.x+delta.x).coerceIn(-x,x),(pan.y+delta.y).coerceIn(-y,y))
                                }
                            }.graphicsLayer {
                                scaleX=scale;scaleY=scale;translationX=pan.x;translationY=pan.y;rotationZ=angle
                            }
                            Box(Modifier.fillMaxSize().graphicsLayer { clip=true }) {
                                if(a.kind=="image") AsyncImage(file,a.name,zoom,onError={ error=true })
                                else {
                                    val bitmap by produceState<Bitmap?>(null,page) {
                                        value=null
                                        val result=withContext(Dispatchers.IO) {
                                            runCatching {
                                                ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                                                    PdfRenderer(fd).use { pdf ->
                                                        pdf.openPage(page).use { p ->
                                                            val factor=2000f/maxOf(p.width,p.height)
                                                            val b=Bitmap.createBitmap((factor*p.width).toInt(),(factor*p.height).toInt(),Bitmap.Config.ARGB_8888)
                                                            b.eraseColor(android.graphics.Color.WHITE)
                                                            p.render(b,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                                            b to pdf.pageCount
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        result.onSuccess { pages=it.second;value=it.first }.onFailure { error=true }
                                    }
                                    bitmap?.let { Image(it.asImageBitmap(),a.name,zoom) }
                                }
                            }
                        }
                    }
                }
                if(a.kind=="image" || a.type=="application/pdf"){
                    val images=list.filter { it.kind=="image" }
                    val image=a.kind=="image"
                    val index=if(image) images.indexOf(a) else page
                    val count=if(image) images.size else pages
                    fun go(i:Int){ if(image) change(images[i]) else page=i }
                    if(image && !error) {
                        Row(Modifier.fillMaxWidth(),Arrangement.SpaceEvenly) {
                            TextButton({copy(false,angle)}){ Text(tr("Копия JPEG 85%","JPEG copy 85%")) }
                            TextButton({copy(true,angle)}){ Text(tr("Копия 1:1","Square copy")) }
                        }
                    }
                    Row(Modifier.fillMaxWidth(),Arrangement.SpaceEvenly,Alignment.CenterVertically) {
                        val previous = if (image) tr("Предыдущее фото","Previous image") else tr("Предыдущая страница","Previous page")
                        val next = if (image) tr("Следующее фото","Next image") else tr("Следующая страница","Next page")
                        TextButton({go(index-1)},Modifier.semantics { contentDescription = previous },enabled=index>0){
                            Text("←",Modifier.clearAndSetSemantics {})
                        }
                        Text("${index+1} / $count")
                        TextButton({angle=(angle+90)%360}){Text(tr("Поворот","Rotate"))}
                        TextButton({go(index+1)},Modifier.semantics { contentDescription = next },enabled=index+1<count){
                            Text("→",Modifier.clearAndSetSemantics {})
                        }
                    }
                }
            }
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun Playback(a:Attachment,error:()->Unit) {
    val c=LocalContext.current
    val prefs=remember { c.getSharedPreferences("positions",Context.MODE_PRIVATE) }
    val owner=LocalLifecycleOwner.current
    val player=remember(a.hash) {
        ExoPlayer.Builder(c).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT,true)
            setHandleAudioBecomingNoisy(true)
        }
    }
    DisposableEffect(owner,player) {
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_STOP) player.pause()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(player) {
        val listener=object: Player.Listener {
            override fun onPlayerError(e:PlaybackException) { error() }
        }
        player.addListener(listener)
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(a.file(c))))
        player.seekTo(prefs.getLong(a.hash,0L))
        player.prepare()
        player.play()
        onDispose {
            val position=if(player.playbackState==Player.STATE_ENDED) 0L else player.currentPosition
            prefs.edit().putLong(a.hash,position).apply()
            player.removeListener(listener)
            player.release()
        }
    }
    var volume by remember { mutableFloatStateOf(1f) }
    var speed by remember { mutableFloatStateOf(1f) }
    Column(Modifier.fillMaxSize()) {
        AndroidView(factory={ PlayerView(it).apply { this.player=player;controllerShowTimeoutMs=if(a.kind=="audio") 0 else 4000 } },
            modifier=Modifier.fillMaxWidth().weight(1f),onRelease={it.player=null},onReset=null)
        Row(Modifier.padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){
            val volumeLabel = tr("Громкость","Volume")
            val speedLabel = tr("Скорость воспроизведения","Playback speed")
            val speedValue = "$speed×"
            Text(volumeLabel,Modifier.clearAndSetSemantics {})
            Slider(volume,{volume=it;player.volume=it},Modifier.weight(1f).semantics { contentDescription = volumeLabel })
            TextButton({speed=if(speed>=2f) .5f else speed+.25f;player.setPlaybackSpeed(speed)},
                Modifier.semantics { contentDescription = speedLabel; stateDescription = speedValue }) {
                Text(speedValue,Modifier.clearAndSetSemantics {})
            }
        }
    }
}

@Composable
fun MediaLibrary(notes:List<Note>,open:(Note)->Unit) {
    val c=LocalContext.current
    val entries by produceState<List<Pair<Note,Attachment>>?>(null,notes) {
        value=withContext(Dispatchers.Default) {
            notes.filter { it.status!=2 }.flatMap { n -> attachments(n.media).map { n to it } }
        }
    }
    var selected by rememberSaveable { mutableStateOf("") }
    val labels=mapOf("" to tr("Все","All"),"image" to tr("Фото","Images"),
        "video" to tr("Видео","Video"),"audio" to tr("Аудио","Audio"),"file" to tr("Файлы","Files"))
    val filtered=remember(entries,selected) {
        entries.orEmpty().filter { (_,a) ->
            selected.isEmpty() || (a.kind.takeIf { it in labels } ?: "file")==selected
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal=12.dp),
            horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            labels.forEach { (key,title) -> FilterChip(selected==key,{selected=key},{Text(title)}) }
        }
        if(entries==null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if(filtered.isEmpty()) Text(tr("Здесь пока нет вложений","No attachments yet"),Modifier.padding(20.dp))
        LazyColumn(Modifier.weight(1f)) {
            items(filtered) { (n,a) ->
                ListItem(modifier=Modifier.clickable { open(n) },
                    leadingContent={ Preview(a) },
                    headlineContent={ Text(a.name,maxLines=2,overflow=TextOverflow.Ellipsis) },
                    supportingContent={
                        Text(n.title.ifBlank { n.body.take(80) },maxLines=1,overflow=TextOverflow.Ellipsis)
                        Text(a.type+" · "+Formatter.formatFileSize(c,a.size))
                    })
            }
        }
    }
}

internal suspend fun pruneMedia(directory:File,notes:suspend ()->List<Note>):Long {
    val threshold=System.currentTimeMillis()-86_400_000L
    val candidates=directory.listFiles().orEmpty().filter {
        it.name.matches(digestPattern) && it.isFile && it.lastModified() in 1L until threshold &&
            !java.nio.file.Files.isSymbolicLink(it.toPath())
    }
    if(candidates.isEmpty()) return 0L
    val used=hashSetOf<String>()
    fun visit(n:Note,depth:Int) {
        check(depth<=1)
        val media=JSONArray(n.media.ifBlank { "[]" })
        for(i in 0 until media.length()) {
            val hash=media.getJSONObject(i).getString("hash")
            require(hash.matches(digestPattern))
            used.add(hash)
        }
        if(n.history.isNotBlank() && n.history!="[]") {
            val history=kotlinx.serialization.json.Json.decodeFromString<List<Note>>(n.history)
            history.forEach { visit(it,depth+1) }
        }
    }
    // Fail closed on malformed history. Include archived notes and trash without filtering.
    notes().forEach { visit(it,0) }
    var freed=0L
    for(f in candidates) {
        currentCoroutineContext().ensureActive()
        synchronized(pinnedFiles) {
            if(f.name !in used && f.name !in pinnedFiles && f.lastModified() in 1L until threshold) {
                val length=f.length()
                if(f.delete()) freed+=length
            }
        }
    }
    return freed
}

@Composable
fun StoragePanel() {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val summary by produceState("",refresh) {
        value=withContext(Dispatchers.IO) {
            val files=File(c.filesDir,"media").listFiles().orEmpty().filter { it.name.matches(digestPattern) }
            tr("Вложений","Attachments")+" · "+files.size+" · "+
                Formatter.formatFileSize(c,files.sumOf { it.length() })+"\n"+
                tr("Свободно","Free")+" · "+Formatter.formatFileSize(c,c.filesDir.usableSpace)
        }
    }
    Column(Modifier.fillMaxWidth().padding(vertical=6.dp)) {
        Text(summary,style=MaterialTheme.typography.bodyMedium)
        TextButton({confirm=true},enabled=!busy) { Text(tr("Очистить хранилище","Clean storage")) }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    if(confirm) {
        AlertDialog({confirm=false},title={Text(tr("Удалить неиспользуемые файлы?","Delete unused files?"))},
            text={Text(tr("Сохраним вложения заметок, архива, корзины, истории, файлы текущего сеанса и файлы младше суток.",
                "Keeps attachments in notes, archive, trash, history, files used this session and files less than a day old."))},
            confirmButton={TextButton({
                confirm=false
                busy=true
                scope.launch {
                    try {
                        val bytes=withContext(Dispatchers.IO){
                            pruneMedia(File(c.filesDir,"media")){ db(c).dao().all() }
                        }
                        c.warn(tr("Освобождено ","Freed ")+Formatter.formatFileSize(c,bytes))
                    } catch(e:CancellationException){ throw e }
                    catch(_:Exception){ c.warn(tr("Очистка прервана","Cleanup interrupted")) }
                    finally { busy=false; refresh++ }
                }
            }) {Text(tr("Очистить","Clean"))}},
            dismissButton={TextButton({confirm=false}){Text(tr("Отмена","Cancel"))}})
    }
}
