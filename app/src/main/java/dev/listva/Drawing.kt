package dev.listva

import androidx.core.graphics.createBitmap
import androidx.core.graphics.withScale

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as NativeCanvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*
import kotlin.math.*

internal suspend fun photosPdf(c:Context,images:List<Attachment>):Attachment {
    val tmp=c.temp(".pdf")
    try {
        val pdf=PdfDocument()
        try {
            images.forEachIndexed { index,item ->
                currentCoroutineContext().ensureActive()
                val bitmap=decodePhoto(c,item)
                try {
                    val landscape=bitmap.width>bitmap.height
                    val w=if(landscape) 842 else 595
                    val h=if(landscape) 595 else 842
                    val page=pdf.startPage(PdfDocument.PageInfo.Builder(w,h,index+1).create())
                    try {
                        val scale=min(w.toFloat()/bitmap.width,h.toFloat()/bitmap.height)
                        val x=(w-scale*bitmap.width)/2
                        val y=(h-scale*bitmap.height)/2
                        page.canvas.drawBitmap(bitmap,null,RectF(x,y,w-x,h-y),Paint(Paint.FILTER_BITMAP_FLAG))
                    } finally { pdf.finishPage(page) }
                } finally { bitmap.recycle() }
            }
            tmp.outputStream().use { pdf.writeTo(it) }
        } finally { pdf.close() }
        return ingest(c,tmp.uri(c)){}.copy(name=tr("Фотографии","Photos")+".pdf")
    } finally { tmp.delete() }
}

private data class Line(val points:List<Offset>,val color:Int,val width:Float)
private fun NativeCanvas.renderPhoto(photo:Bitmap,lines:List<Line>,light:Float,contrast:Float) {
    val bias=light+128*(1-contrast)
    val paint=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    paint.colorFilter=ColorMatrixColorFilter(floatArrayOf(
        contrast,0f,0f,0f,bias, 0f,contrast,0f,0f,bias, 0f,0f,contrast,0f,bias, 0f,0f,0f,1f,0f))
    drawBitmap(photo,0f,0f,paint)
    paint.colorFilter=null
    paint.strokeCap=Paint.Cap.ROUND
    lines.forEach { line ->
        paint.color=line.color
        paint.strokeWidth=line.width
        for(i in 1 until line.points.size) {
            val a=line.points[i-1]
            val b=line.points[i]
            drawLine(a.x,a.y,b.x,b.y,paint)
        }
    }
}

@Composable
internal fun Drawing(a:Attachment?,cancel:()->Unit,done:(Attachment)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val lines=remember { mutableStateListOf<Line>() }
    val ink=remember { mutableStateListOf<Offset>() }
    val palette=listOf(
        0xff191923.toInt() to tr("Чёрный", "Black"),
        0xff1467eb.toInt() to tr("Синий", "Blue"),
        0xffe14242.toInt() to tr("Красный", "Red"),
        0xff09835a.toInt() to tr("Зелёный", "Green"),
        -1 to tr("Белый", "White")
    )
    var color by remember { mutableIntStateOf(palette.first().first) }
    var width by remember { mutableFloatStateOf(8f) }
    var light by remember { mutableFloatStateOf(0f) }
    var contrast by remember { mutableFloatStateOf(1f) }
    var crop by remember { mutableStateOf<RectF?>(null) }
    var cropping by remember { mutableStateOf(false) }
    var adjust by remember { mutableStateOf(false) }
    val error=tr("Не удалось обработать изображение","Unable to process image")
    val image by produceState<Bitmap?>(null,a) {
        try {
            value=withContext(Dispatchers.IO) {
                if(a!=null) decodePhoto(c,a)
                else createBitmap(1200, 1600).apply { eraseColor(-1) }
            }
        } catch(e:CancellationException) { throw e }
        catch(_:Exception){ Toast.makeText(c,error,Toast.LENGTH_LONG).show();cancel() }
    }
    Dialog({ if(!busy) cancel() },DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxSize()) {
            val photo=image
            if(photo==null) {
                Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){ CircularProgressIndicator() }
                return@Surface
            }
            val w=photo.width.toFloat()
            val h=photo.height.toFloat()
            Column(Modifier.safeDrawingPadding().padding(10.dp)) {
                Row(Modifier.fillMaxWidth(),Arrangement.SpaceBetween) {
                    TextButton(cancel,enabled=!busy){Text(tr("Отмена","Cancel"))}
                    val undoLabel = if (crop != null) tr("Отменить кадрирование", "Undo crop")
                        else tr("Отменить штрих", "Undo stroke")
                    TextButton({if(crop!=null) crop=null else lines.removeAt(lines.lastIndex)},
                        Modifier.semantics { contentDescription = undoLabel },
                        enabled=!busy && (crop!=null || lines.isNotEmpty())) {
                        Text("↶", Modifier.clearAndSetSemantics {})
                    }
                    Button({
                        val snapshot=lines.toList()
                        val bounds=crop ?: RectF(0f,0f,w,h)
                        val exposure=light
                        val gain=contrast
                        busy=true
                        scope.launch {
                            try {
                                val result=withContext(Dispatchers.IO){
                                    val tmp=c.temp(".png")
                                    val dest=createBitmap(bounds.width().roundToInt(), bounds.height().roundToInt())
                                    try {
                                        NativeCanvas(dest).apply {
                                            translate(-bounds.left,-bounds.top)
                                            renderPhoto(photo,snapshot,exposure,gain)
                                        }
                                        tmp.outputStream().use { check(dest.compress(Bitmap.CompressFormat.PNG,100,it)) }
                                        ingest(c,tmp.uri(c)){}.copy(name=(a?.name?.substringBeforeLast('.') ?: tr("Рисунок","Drawing"))+"-edit.png")
                                    } finally { dest.recycle();tmp.delete() }
                                }
                                done(result)
                            } catch(e:CancellationException){ throw e }
                            catch(_:Exception){ Toast.makeText(c,error,Toast.LENGTH_LONG).show() }
                            finally { busy=false }
                        }
                    },enabled=!busy && (a!=null || lines.isNotEmpty())){Text(tr("Сохранить копию","Save copy"))}
                }
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Box(Modifier.fillMaxWidth().weight(1f).background(Color(0xff68686b)),contentAlignment=Alignment.Center) {
                    Canvas(Modifier.aspectRatio(w/h).pointerInput(cropping,color,width,busy) {
                        if(busy) return@pointerInput
                        fun point(p:Offset) = Offset((p.x*w/size.width).coerceIn(0f,w),(p.y*h/size.height).coerceIn(0f,h))
                        var origin=Offset.Zero
                        detectDragGestures(onDragStart={ origin=point(it); ink.clear();ink.add(origin) },
                            onDragEnd={
                                if(!cropping && ink.size>=2) lines.add(Line(ink.toList(),color,width))
                                ink.clear()
                            },onDragCancel={ink.clear()}) { change,_ ->
                            change.consume()
                            val p=point(change.position)
                            if(cropping) {
                                val r=RectF(min(origin.x,p.x),min(origin.y,p.y),max(origin.x,p.x),max(origin.y,p.y))
                                if(r.width()>=16 && r.height()>=16) crop=r
                            } else ink.add(p)
                        }
                    }) {
                        drawIntoCanvas {
                            val canvas=it.nativeCanvas
                            canvas.withScale(size.width / w, size.height / h) {
                                canvas.clipRect(0f,0f,w,h)
                                canvas.renderPhoto(photo,if(ink.isEmpty()) lines else lines+Line(ink,color,width),light,contrast)
                                crop?.let { bounds ->
                                    canvas.clipOutRect(bounds)
                                    canvas.drawColor(0x99000000.toInt())
                                }
                            }
                        }
                    }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                    FilterChip(!cropping && !adjust,{cropping=false;adjust=false},{Text(tr("Перо","Pen"))})
                    FilterChip(cropping,{cropping=true;adjust=false},{Text(tr("Кадр","Crop"))})
                    FilterChip(adjust,{adjust=true;cropping=false},{Text(tr("Свет","Light"))})
                }
                when {
                    cropping -> Text(tr("Выделите прямоугольник пальцем","Drag to select a rectangle"))
                    adjust -> {
                        val brightnessLabel = tr("Яркость", "Brightness")
                        val contrastLabel = tr("Контраст", "Contrast")
                        Text(brightnessLabel, Modifier.clearAndSetSemantics {})
                        Slider(light, { light = it }, Modifier.semantics { contentDescription = brightnessLabel },
                            valueRange = -100f..100f)
                        Text(contrastLabel, Modifier.clearAndSetSemantics {})
                        Slider(contrast, { contrast = it }, Modifier.semantics { contentDescription = contrastLabel },
                            valueRange = .25f..2f)
                    }
                    else -> {
                        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            palette.forEach { (shade, label) ->
                                Box(Modifier.size(40.dp).background(Color(shade),CircleShape)
                                    .border(if(shade==color) 4.dp else 1.dp,MaterialTheme.colorScheme.primary,CircleShape)
                                    .selectable(selected = shade == color, role = Role.RadioButton) { color = shade }
                                    .semantics { contentDescription = label })
                            }
                        }
                        val widthLabel = tr("Толщина пера", "Pen width")
                        Slider(width, { width = it }, Modifier.semantics { contentDescription = widthLabel },
                            valueRange = 2f..48f)
                    }
                }
            }
        }
    }
}
