package dev.listva

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BackupTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun embedsHistoricalFilesAndChecksHashes() {
        val temp = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        val payload = ByteArray(300000).also { java.security.SecureRandom().nextBytes(it) }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val source = File(context.filesDir, "media/$hash")
        source.parentFile!!.mkdirs()
        check(source.createNewFile())
        try {
            source.writeBytes(payload)
            val attachment = Attachment(hash, "sample.bin", "application/octet-stream", payload.size.toLong())
            val revision = Note(media = "[${attachment.json()}]")
            val note = revision.copy(media = "[]", history = kotlinx.serialization.json.Json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(Note.serializer()), listOf(revision)))
            val snapshot = Snapshot(listOf(note))
            val uri = Uri.fromFile(File(temp, "backup.lsv"))
            saveArchive(context, uri, snapshot, "")
            source.writeBytes(ByteArray(payload.size))
            assertEquals(snapshot, loadArchive(context, uri, "", temp))
            assertArrayEquals(payload, File(temp, hash).readBytes())
            assertTrue(runCatching { saveArchive(context, uri, snapshot, "") }.isFailure)
        } finally {
            source.delete()
            temp.deleteRecursively()
        }
    }

    @Test fun encryptedRoundTripAndWrongKey() {
        val temp = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        try {
            val file = File(temp, "backup.lsv")
            val uri = Uri.fromFile(file)
            val snapshot = Snapshot(listOf(Note(title = "Закрытая тетрадь", body = "🔐".repeat(70000),
                tags = "проект", status = 1)), grid = true, theme = 3)
            saveArchive(context, uri, snapshot, "sample test пароль")
            assertFalse(file.readBytes().decodeToString().contains("Закрытая тетрадь"))
            assertTrue(runCatching { loadArchive(context, uri, "incorrect", temp) }.isFailure)
            assertEquals(snapshot, loadArchive(context, uri, "sample test пароль", temp))
        } finally { temp.deleteRecursively() }
    }

    @Test fun rejectUnsafeNamesCorruptionTruncationAndTrailingData() {
        val temp = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        try {
            val file = File(temp, "backup.lsv")
            val uri = Uri.fromFile(file)
            val invalid = Snapshot(listOf(Note(media = """[{"hash":"../outside","size":0}]""")))
            assertTrue(runCatching { saveArchive(context, uri, invalid, "") }.isFailure)
            val snapshot = Snapshot(listOf(Note(title = "Notebook")))
            saveArchive(context, uri, snapshot, "")
            assertEquals(snapshot, loadArchive(context, uri, "", temp))
            val bytes = file.readBytes()
            for (bad in listOf(bytes.copyOf(bytes.size - 1), bytes + 0.toByte(), bytes.clone().apply { this[30]++ })) {
                file.writeBytes(bad)
                assertTrue(runCatching { loadArchive(context, uri, "", temp) }.isFailure)
            }
        } finally { temp.deleteRecursively() }
    }
}

