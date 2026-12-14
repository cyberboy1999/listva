package dev.listva

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class StorageTest {
    @Test fun keepRecentRevisionWithoutTruncatingCurrentText() {
        val recent = Note(body = "Новая версия".repeat(20000))
        val old = Note(body = "Old".repeat(340000))
        val current = Note(body = "🍁".repeat(180000),
            history = Json.encodeToString(listOf(recent, old)))
        assertTrue(runCatching { current.validateSize() }.isFailure)
        val fitted = current.fitForStorage()
        fitted.validateSize()
        assertEquals(current.body, fitted.body)
        assertEquals(listOf(recent), Json.decodeFromString<List<Note>>(fitted.history))
    }

    @Test fun refuseExcessTextEvenWithEmptyHistory() {
        val row = Note(body = "я".repeat(900000))
        assertTrue(runCatching { row.fitForStorage() }.isFailure)
        assertTrue(runCatching { row.validateSize() }.isFailure)
    }

    @Test fun utf8BoundaryIncludesAllColumnsAndSurrogatePairs() {
        val base = Note()
        val limit = MAX_NOTE_BYTES - base.id.length - base.media.length - base.history.length
        val row = base.copy(body = "x".repeat(limit - 4), tags = "🍁")
        row.validateSize()
        assertSame(row, row.fitForStorage())
        assertTrue(runCatching { row.copy(repeatRule = "1").validateSize() }.isFailure)
    }
}
