package dev.listva

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.DataOutputStream
import java.nio.ByteBuffer
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.UUID

class RestoreTest {
    @Test fun retryRemovesInterruptedStagingDirectory() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val orphan = File(context.filesDir, "restore-${UUID.randomUUID()}")
        val unrelated = File(context.filesDir, "restore-test-${UUID.randomUUID()}")
        val archive = File.createTempFile("restore-retry", ".lsv", context.cacheDir)
        val note = Note(title = "Restore retry fixture")
        val dao = db(context).dao()
        try {
            check(orphan.mkdir() && unrelated.mkdir())
            File(orphan, "a".repeat(64)).writeText("Partial staged attachment")
            File(unrelated, "marker").writeText("Keep")
            val uri = Uri.fromFile(archive)
            saveArchive(context, uri, Snapshot(listOf(note)), "")

            assertEquals(1, restore(context, uri, ""))
            assertFalse(orphan.exists())
            assertEquals("Keep", File(unrelated, "marker").readText())
            assertEquals(note, dao.get(note.id))
        } finally {
            dao.remove(note.id)
            orphan.deleteRecursively()
            unrelated.deleteRecursively()
            archive.delete()
        }
        Unit
    }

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

    @Test fun truncatedArchiveDoesNotPublishAttachmentsOrNotes() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dao = db(ctx).dao()
        val media = File(ctx.filesDir, "media").apply { mkdirs() }
        val payload = UUID.randomUUID().toString().repeat(9000).toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val asset = File(media, hash)
        check(asset.createNewFile())
        val archive = File.createTempFile("incomplete-archive", ".lsv", ctx.cacheDir)
        val uri = Uri.fromFile(archive)
        val attachment = Attachment(hash, "synthetic.txt", "text/plain", payload.size.toLong())
        val note = Note(title = "Interrupted restore fixture", media = "[${attachment.json()}]")
        fun stagingDirectories() = ctx.filesDir.list().orEmpty().filter { it.startsWith("restore-") }.toSet()
        try {
            asset.writeBytes(payload)
            // Damage only the final record. The media payload is otherwise complete.
            saveArchive(ctx, uri, Snapshot(listOf(note)), "")
            val complete = archive.readBytes()
            check(asset.delete())
            archive.writeBytes(complete.copyOf(complete.size - 1))
            val stagingBefore = stagingDirectories()
            val failure = runCatching { restore(ctx, uri, "") }.exceptionOrNull()
            assertTrue("Expected EOF after staging the media", failure is java.io.EOFException)
            assertNull(dao.get(note.id))
            assertFalse(asset.exists())
            assertEquals(stagingBefore, stagingDirectories())

            archive.writeBytes(complete)
            assertEquals(1, restore(ctx, uri, ""))
            assertEquals(note, dao.get(note.id))
            assertArrayEquals(payload, asset.readBytes())
        } finally {
            dao.remove(note.id)
            asset.delete()
            archive.delete()
        }
        Unit
    }

    @Test fun restoreChecksFreeSpaceBeforeReadingMediaPayload() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val available = ctx.filesDir.usableSpace
        org.junit.Assume.assumeTrue(available in (32L * 1024 * 1024)..(128L * 1024 * 1024 * 1024))
        val archive = File.createTempFile("space-preflight", ".lsv", ctx.cacheDir)
        val uri = Uri.fromFile(archive)
        val hash = MessageDigest.getInstance("SHA-256").digest(UUID.randomUUID().toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        val note = Note(title = "Space preflight fixture")
        val dao = db(ctx).dao()
        fun writeHeader(declaredSize: Long) {
            val attachment = Attachment(hash, "synthetic.bin", "application/octet-stream", declaredSize)
            val snapshot = Snapshot(listOf(note.copy(media = "[${attachment.json()}]")))
            val metadata = Json.encodeToString(Snapshot.serializer(), snapshot).encodeToByteArray()
            val magic = 0x4C535631 // LSV1
            DataOutputStream(archive.outputStream()).use { out ->
                out.writeInt(magic)
                out.writeBoolean(false)
                out.write(ByteArray(16))
                listOf(metadata, byteArrayOf()).forEachIndexed { index, bytes ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    digest.update(ByteBuffer.allocate(12).putInt(magic).putLong(index.toLong()).array())
                    out.writeInt(bytes.size + 32)
                    out.write(bytes)
                    out.write(digest.digest(bytes))
                }
            }
        }

        try {
            writeHeader(1)
            assertTrue(runCatching { restore(ctx, uri, "") }.exceptionOrNull() is java.io.EOFException)
            writeHeader(available)
            assertTrue(runCatching { restore(ctx, uri, "") }.exceptionOrNull() is IllegalArgumentException)
            assertNull(dao.get(note.id))
            assertFalse(File(ctx.filesDir, "media/$hash").exists())
        } finally {
            dao.remove(note.id)
            archive.delete()
        }
        Unit
    }
}
