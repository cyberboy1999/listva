package dev.listva

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class RestoreTest {
    @Test fun restoreIntoRoomAndSkipDuplicate() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val dao=db(ctx).dao()
        val key="Listva synthetic transfer"
        val file=File(ctx.cacheDir,"roundtrip.lsv")
        val inbound=File(ctx.cacheDir,"incoming.lsv")
        val imported=inbound.exists()
        val source=if(imported)inbound else file
        val marker="Transfer"+UUID.randomUUID().toString().take(8)
        val note=Note(title=marker,body="Только синтетические данные",status=1)
        if(!imported)saveArchive(ctx,Uri.fromFile(source),Snapshot(listOf(note)),key)
        val expected=if(imported)loadArchive(ctx,Uri.fromFile(source),key,ctx.cacheDir).notes.single() else note
        check(expected.body==note.body && expected.title.startsWith("Transfer") && dao.get(expected.id)==null)
        val uri=Uri.fromFile(source)
        try {
            assertEquals(1,restore(ctx,uri,key))
            assertEquals(expected,dao.get(expected.id))
            assertEquals(expected,dao.search(tokens(expected.title)).first().single())
            assertEquals(0,restore(ctx,uri,key))
            android.util.Log.i("ListvaTest","roomRestore fromOtherDevice=$imported")
        }finally{
            dao.remove(expected.id)
            if(imported)inbound.delete()
        }
        Unit
    }
}
