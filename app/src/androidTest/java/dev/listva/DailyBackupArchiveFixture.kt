package dev.listva

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class DailyBackupArchiveFixture {
    @Test fun validatesScheduledOutput() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("dailyFixture") == "true")
        val context = instrument.targetContext
        val archive = File(context.cacheDir, "daily-fixture.lsv")
        val staging = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "daily-stage-").toFile()
        try {
            val snapshot = loadArchive(context, Uri.fromFile(archive), "ListvaSyntheticDaily2026", staging)
            assertTrue(snapshot.notes.any { note ->
                note.title == "ListvaRebootProof20261215" || note.body == "ListvaRebootProof20261215"
            })
        } finally {
            staging.deleteRecursively()
            archive.delete()
        }
    }
}
