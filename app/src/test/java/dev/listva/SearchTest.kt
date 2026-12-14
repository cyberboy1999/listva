package dev.listva
import org.junit.Assert.*
import org.junit.Test
class SearchTest {
    @Test fun punctuation() { assertEquals("", tokens(" '!*? ")) }
    @Test fun prefixes() { assertEquals("ёж* milk*", tokens("Ёж-MILK!")) }
}

