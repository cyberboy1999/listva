package dev.listva

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
@Entity(indices=[Index("due")])
data class Note(
    @PrimaryKey val id:String=UUID.randomUUID().toString(),
    val title:String="", val body:String="", val tags:String="", val folder:String="",
    val media:String="[]", val due:Long=0, val repeatRule:String="", val done:Boolean=false,
    val status:Int=0, val pinned:Boolean=false, val favorite:Boolean=false, val color:Int=0,
    val created:Long=System.currentTimeMillis(), val modified:Long=created,
    val history:String="[]"
)

@Fts4(tokenizer=FtsOptions.TOKENIZER_UNICODE61)
@Entity
data class Words(val owner:String,val content:String)

fun tokens(query:String)=Regex("[\\p{L}\\p{N}]+").findAll(query.lowercase()).take(20)
    .joinToString(" "){it.value.take(64)+"*"}

@Dao
abstract class Notes {
    @Query("SELECT * FROM Note") abstract suspend fun all():List<Note>
    @Query("SELECT * FROM Note WHERE id=:id") abstract suspend fun get(id:String):Note?
    @Query("SELECT * FROM Note WHERE due>0 AND status!=2 AND done=0 ORDER BY due")
    abstract suspend fun activeAlarms():List<Note>
    @Query("SELECT * FROM Note ORDER BY pinned DESC, modified DESC")
    abstract fun watch():Flow<List<Note>>
    @Query("SELECT * FROM Note WHERE id IN (SELECT owner FROM Words WHERE content MATCH :text) ORDER BY pinned DESC, modified DESC")
    abstract fun search(text:String):Flow<List<Note>>
    @Insert abstract suspend fun add(notes:List<Note>)
    @Upsert abstract suspend fun write(note:Note)
    @Insert abstract suspend fun index(words:List<Words>)
    @Query("DELETE FROM Words WHERE owner=:id") abstract suspend fun clearIndex(id:String)
    @Query("DELETE FROM Note WHERE id=:id") abstract suspend fun erase(id:String)

    private fun words(n:Note)=Words(n.id,listOf(n.title,n.body,n.tags,n.folder,mediaNames(n.media)).joinToString(" ").lowercase())
    @Transaction open suspend fun put(note:Note){
        write(note)
        clearIndex(note.id)
        index(listOf(words(note)))
    }
    @Transaction open suspend fun insertAll(notes:List<Note>){
        add(notes)
        index(notes.map(::words))
    }
    @Transaction open suspend fun remove(id:String){
        erase(id)
        clearIndex(id)
    }
}

@Database(entities=[Note::class,Words::class],version=1)
abstract class Store:RoomDatabase(){ abstract fun dao():Notes }

@Volatile private var instance:Store?=null
fun db(context:Context):Store=instance ?: synchronized(Store::class.java){
    instance ?: Room.databaseBuilder(context.applicationContext,Store::class.java,"listva.db")
        .build().also{instance=it}
}
fun tr(ru:String,en:String)=if(java.util.Locale.getDefault().language=="ru") ru else en
