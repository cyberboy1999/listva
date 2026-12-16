package dev.listva

import android.net.Uri
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/** Runs in separate processes under the host interruption scenario. */
class RestoreInterruptionFixture {
    @Test fun runPhase() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val phase = InstrumentationRegistry.getArguments().getString("restoreInterruption")
        assumeTrue(phase != null)
        val app = instrumentation.targetContext
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && app.packageName == "dev.listva.debug")
        val dir = File(app.cacheDir, "restore-interruption")
        val fixture = File(dir, "snapshot.json")
        val archive = File(dir, "complete.lsv")
        val fifo = File(dir, "interrupted.fifo")
        val media = File(app.filesDir, "media").apply { mkdirs() }
        val dao = db(app).dao()
        when (phase) {
            "prepare" -> {
                check(!dir.exists() && dir.mkdir())
                val bytes = ByteArray(2 * 1024 * 1024).also(SecureRandom()::nextBytes)
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                val attachment = Attachment(hash, "Synthetic.dat", "application/octet-stream", bytes.size.toLong())
                val note = Note(title = "Interrupted restore fixture", media = "[${attachment.json()}]")
                val snapshot = Snapshot(listOf(note))
                val source = File(media, hash)
                check(source.createNewFile())
                try {
                    source.writeBytes(bytes)
                    saveArchive(app, Uri.fromFile(archive), snapshot, "")
                    fixture.writeText(Json.encodeToString(Snapshot.serializer(), snapshot))
                } finally {
                    check(source.delete())
                }
                check(dao.get(note.id) == null)
            }
            "interrupt" -> {
                restore(app, Uri.fromFile(fifo), "")
                fail("Host must terminate the app before the archive reaches its final record")
            }
            "verify" -> {
                val note = Json.decodeFromString(Snapshot.serializer(), fixture.readText()).notes.single()
                val hash = attachments(note.media).single().hash
                val target = File(media, hash)
                val staged = app.filesDir.listFiles().orEmpty().filter {
                    it.isDirectory && it.name.startsWith("restore-") && File(it, hash).length() > 0
                }
                try {
                    assertTrue("Expected staged bytes left by process death", staged.isNotEmpty())
                    assertNull(dao.get(note.id))
                    assertFalse(target.exists())
                    assertEquals(1, restore(app, Uri.fromFile(archive), ""))
                    assertEquals(note, dao.get(note.id))
                    assertEquals(2L * 1024 * 1024, target.length())
                    assertTrue("Retry should remove the interrupted stage", staged.none(File::exists))
                } finally {
                    dao.remove(note.id)
                    target.delete()
                    dir.deleteRecursively()
                }
            }
            else -> error("Unknown restore interruption phase")
        }
        Unit
    }
}
