package dev.listva

import java.time.*
import java.time.temporal.ChronoUnit

internal data class Rule(
    val type: Int = 0,
    val step: Int = 1,
    val days: Int = 0,
    val end: Long = 0,
    val anchor: Long = 0,
    val priority: Int = 1
) {
    fun encode() = listOf(type, step, days, end, anchor, priority).joinToString("|")

    companion object {
        fun parse(raw: String): Rule {
            val parts = raw.split('|')
            fun value(i: Int) = parts.getOrNull(i)?.toLongOrNull() ?: 0L
            return Rule(value(0).toInt().coerceIn(0, 6), value(1).toInt().coerceIn(1, 9999),
                value(2).toInt() and 127, value(3).coerceIn(0L, 3000000L),
                value(4).coerceAtLeast(0L), parts.getOrNull(5)?.toIntOrNull()?.coerceIn(0,2) ?: 1)
        }
    }

    // Calendar arithmetic keeps the original day and wall time through shorter months and DST gaps.
    fun next(due: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        if (type == 0) return 0
        val start = anchor.takeIf { it > 0 } ?: due
        val limit = maxOf(now, due)
        val base = Instant.ofEpochMilli(start).atZone(zone).toLocalDateTime()
        val target = Instant.ofEpochMilli(limit).atZone(zone).toLocalDateTime()
        val candidate = when (type) {
            5 -> (0L..7L).asSequence().map { target.toLocalDate().plusDays(it) }
                .filter { days and (1 shl (it.dayOfWeek.value - 1)) != 0 }
                .map { it.atTime(base.toLocalTime()).atZone(zone) }
                .firstOrNull { it.toInstant().toEpochMilli() > limit } ?: return 0
            6 -> {
                val interval = step * 60000L
                Instant.ofEpochMilli(start + ((limit - start) / interval + 1) * interval).atZone(zone)
            }
            else -> {
                val unit = when (type) {
                    1 -> ChronoUnit.DAYS
                    2 -> ChronoUnit.WEEKS
                    3 -> ChronoUnit.MONTHS
                    else -> ChronoUnit.YEARS
                }
                var n = maxOf(0L, unit.between(base, target) / step)
                var occurrence = base.plus(n * step, unit).atZone(zone)
                while (occurrence.toInstant().toEpochMilli() <= limit) {
                    occurrence = base.plus(++n * step, unit).atZone(zone)
                }
                occurrence
            }
        }
        if (end > 0 && candidate.toLocalDate().toEpochDay() > end) return 0
        return candidate.toInstant().toEpochMilli()
    }
}
