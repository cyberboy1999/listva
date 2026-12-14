package dev.listva

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class VaultTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val password = "test only 12345"

    @Test fun encryptedFilesAndPortableTransfer() {
        val temp = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        try {
            val text = "Private notebook 89c1d"
            val name = "Sensitive name.txt"
            val contents = "Very private file".repeat(22000).encodeToByteArray()
            val source = SealedEntry.create(temp, password)
                .persist(VaultNote(title = text, body = "Кофе ☕"))
                .attach(name, "text/plain", contents.inputStream())
                .attach("empty", "text/plain", byteArrayOf().inputStream())
            val archive = ByteArrayOutputStream().also { source.pack(it) }.toByteArray()
            val raw = archive.decodeToString()
            assertFalse(raw.contains(text))
            assertFalse(raw.contains(name))
            assertFalse(raw.contains("Very private file"))
            assertTrue(runCatching { SealedEntry.unlock(source.dir, "wrong secret") }.isFailure)
            val imported = SealedEntry.unpack(temp, archive.inputStream(), password)
            val restored = SealedEntry.unlock(imported.dir, password)
            assertEquals(source.note, restored.note)
            val out = ByteArrayOutputStream()
            restored.extract(restored.note.files.first(), out)
            assertArrayEquals(contents, out.toByteArray())
            assertTrue(restored.dir != source.dir)
        } finally { temp.deleteRecursively() }
    }

    @Test fun rejectsTamperingAndTruncationWithoutChangingOriginal() {
        val temp = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdir() }
        try {
            val entry = SealedEntry.create(temp, password)
                .attach("x.txt", "text/plain", "synthetic content".byteInputStream())
            val archive = ByteArrayOutputStream().also { entry.pack(it) }.toByteArray()
            val bad = archive.clone().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
            for (bytes in listOf(bad, archive.copyOf(archive.size - 1))) {
                assertTrue(runCatching { SealedEntry.unpack(temp, bytes.inputStream(), password) }.isFailure)
                assertEquals(1, temp.listFiles()!!.size)
            }
            val saved = SealedEntry.unlock(entry.dir, password)
            saved.extract(saved.note.files.single(), null)
        } finally { temp.deleteRecursively() }
    }
}
