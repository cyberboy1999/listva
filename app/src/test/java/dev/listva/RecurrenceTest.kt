package dev.listva

import java.time.*
import org.junit.Assert.*
import org.junit.Test

class RecurrenceTest {
    private val zone = ZoneId.of("Europe/Paris")
    private fun epoch(day: String) = LocalDateTime.parse(day).atZone(zone).toInstant().toEpochMilli()

    @Test fun monthlyKeepsAnchor() {
        val start = epoch("2024-01-31T12:00")
        val rule = Rule(3, anchor = start)
        val feb = rule.next(start, start, zone)
        assertEquals(epoch("2024-02-29T12:00"), feb)
        assertEquals(epoch("2024-03-31T12:00"), rule.next(feb, feb, zone))
    }

    @Test fun leapDay() {
        val start = epoch("2024-02-29T18:00")
        assertEquals(epoch("2028-02-29T18:00"), Rule(4).next(start, epoch("2027-03-01T10:00"), zone))
    }

    @Test fun gapDoesNotShiftFutureDays() {
        val start = epoch("2024-03-30T02:30")
        val rule = Rule(1, anchor = start)
        val gap = rule.next(start, start, zone)
        assertEquals(epoch("2024-03-31T03:30"), gap)
        assertEquals(epoch("2024-04-01T02:30"), rule.next(gap, gap, zone))
    }

    @Test fun customWeekdaysAndEnd() {
        val start = epoch("2024-01-05T13:00")
        val rule = Rule(5, days = 5, end = LocalDate.parse("2024-01-08").toEpochDay())
        val monday = rule.next(start, start, zone)
        assertEquals(epoch("2024-01-08T13:00"), monday)
        assertEquals(0L, rule.next(monday, monday, zone))
        assertEquals(rule, Rule.parse(rule.encode()))
    }

    @Test fun customIntervalAndMissed() {
        val start = epoch("2024-01-05T23:55")
        assertEquals(epoch("2024-01-06T00:25"), Rule(6, step=15).next(start, epoch("2024-01-06T00:10"), zone))
        assertEquals(0L, Rule().next(start, start, zone))
    }
}
