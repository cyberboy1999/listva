package dev.listva

import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class MediaTest {
    @Test fun cleanupRetainsHistoryTrashDraftsAndNewFiles() = runBlocking(Dispatchers.IO) {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=java.nio.file.Files.createTempDirectory(c.cacheDir.toPath(),"gc-test").toFile()
        val files=(0..5).map {
            val name=UUID.randomUUID().toString().replace("-","").repeat(2)
            File(dir,name).apply {
                writeText("test")
                if(it<5) assertTrue(setLastModified(System.currentTimeMillis()-172800000L))
            }
        }
        fun note(i:Int)=Note(media="""[{"hash":"${files[i].name}"}]""")
        try {
            retainMedia(files[3].name)
            val notes=listOf(note(0).copy(status=2),note(1).copy(status=1,history=Json.encodeToString(listOf(note(2)))))
            assertTrue(runCatching { pruneMedia(dir) { listOf(Note(history="!")) } }.isFailure)
            assertTrue(files.all { it.exists() })
            assertEquals(4L,pruneMedia(dir) { notes })
            files.forEachIndexed { index,f -> assertEquals(index!=4,f.exists()) }
        } finally {
            files.forEach { it.delete() }
            dir.delete()
        }
        Unit
    }

    @Test fun photosToPdfPreservesOrderAndPageOrientation() = runBlocking(Dispatchers.IO) {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val files=mutableListOf<File>()
        try {
            val images=listOf(40 to 80,80 to 40).map { (w,h) ->
                val bitmap=android.graphics.Bitmap.createBitmap(w,h,android.graphics.Bitmap.Config.ARGB_8888)
                val random=java.security.SecureRandom()
                repeat(16) { bitmap.setPixel(it,0,random.nextInt() or 0xff000000.toInt()) }
                val file=c.temp(".png")
                files.add(file)
                file.outputStream().use { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)) }
                bitmap.recycle()
                ingest(c,file.uri(c)){}.also { files.add(it.file(c)) }
            }
            val pdf=photosPdf(c,images)
            files.add(pdf.file(c))
            assertEquals("application/pdf",pdf.type)
            val fd=android.os.ParcelFileDescriptor.open(pdf.file(c),android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            android.graphics.pdf.PdfRenderer(fd).use { doc ->
                assertEquals(2,doc.pageCount)
                doc.openPage(0).use { assertTrue(it.height>it.width) }
                doc.openPage(1).use { assertTrue(it.width>it.height) }
            }
        } finally { files.forEach { it.delete() } }
    }

    @Test fun importIsIndependentDeduplicatedAndRepairable() = runBlocking(Dispatchers.IO) {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val source=File.createTempFile("listva-test-",".txt",File(c.cacheDir,"capture").apply { mkdirs() })
        val payload=UUID.randomUUID().toString().repeat(10000)
        source.writeText(payload)
        val u=FileProvider.getUriForFile(c,c.packageName+".files",source)
        val a=ingest(c,u){}
        val dest=a.file(c)
        try {
            val b=ingest(c,u){}
            assertEquals(a.hash,b.hash)
            assertNotEquals(a.id,b.id)
            assertEquals(a.size,payload.length.toLong())
            dest.writeText("a".repeat(payload.length))
            assertEquals(a.hash,ingest(c,u){}.hash)
            assertTrue(source.delete())
            assertEquals(payload,dest.readText())
            val search=mediaNames(JSONArray().put(a.copy(caption="подпись").json()).toString())
            assertTrue(search.contains(source.name))
            assertTrue(search.contains("подпись"))
            assertTrue(mediaNames("[]").isBlank())
            assertTrue(mediaNames("bad").isBlank())
        } finally {
            source.delete()
            dest.delete()
        }
        Unit
    }
}
