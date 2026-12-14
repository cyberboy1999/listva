package dev.listva
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
class StorageTest {
    @Test fun stress() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val database=Room.inMemoryDatabaseBuilder(ctx,Store::class.java).build()
        try {
            val dao=database.dao()
            val rows=List(10000){Note(title="Листок $it",body="Молоко",tags="дела")}
            val start=System.nanoTime()
            dao.insertAll(rows)
            val read=System.nanoTime()
            assertEquals(1,dao.search(tokens("МОЛ 9999")).first().size)
            android.util.Log.i("ListvaTest","writeMs="+(read-start)/1000000+" searchMs="+(System.nanoTime()-read)/1000000)
            dao.put(rows.last().copy(body="Кофе"))
            assertTrue(dao.search(tokens("мол 9999")).first().isEmpty())
            dao.remove(rows.last().id)
            assertNull(dao.get(rows.last().id))
        } finally { database.close() }
    }
}
