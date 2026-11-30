package com.discounteer.extract

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** Finds offer expiry dates ("ends Sunday", "valid until 5 Dec", "expires 12/31 at 11:59pm", "48 hours only"...). */
object ExpiryParser {

    data class Found(val position: Int, val at: Instant, val phrase: String)

    private const val MONTHS = "jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"
    private const val WEEKDAYS = "mon(?:day)?|tue(?:s(?:day)?)?|wed(?:nesday)?|thu(?:r(?:s(?:day)?)?)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?"

    private val TRIGGER = Regex(
        "(?i)\\b(expir(?:es|e|ing|y|ation)(?:\\s+date)?|ends?|ending|closes?|valid\\s+(?:until|through|thru|till|to|before)|" +
            "good\\s+(?:until|through|thru|till)|available\\s+(?:until|through|thru|till)|redeem\\s+by|use\\s+(?:it\\s+)?by|" +
            "until|till|through|thru|by|before|last\\s+(?:day|chance))\\b",
    )

    private val REL_DAY = Regex("(?i)^(tonight|today|midnight|tomorrow)\\b")
    private val IN_DURATION = Regex("(?i)^in\\s+(\\d{1,3}|one|two|three|24|48|72)\\s*(hours?|hrs?|days?)\\b")
    private val ISO = Regex("^(\\d{4})-(\\d{2})-(\\d{2})\\b")
    private val MONTH_DAY = Regex("(?i)^(?:(?:$WEEKDAYS)\\.?,?\\s+)?($MONTHS)\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?\\b(?:,?\\s+(\\d{4}))?")
    private val DAY_MONTH = Regex("(?i)^(?:(?:$WEEKDAYS)\\.?,?\\s+)?(\\d{1,2})(?:st|nd|rd|th)?\\s+(?:of\\s+)?($MONTHS)\\b\\.?(?:,?\\s+(\\d{4}))?")
    private val NUMERIC = Regex("^(\\d{1,2})[/.](\\d{1,2})(?:[/.](\\d{2}|\\d{4}))?\\b")
    private val WEEKDAY = Regex("(?i)^(?:this\\s+|next\\s+)?($WEEKDAYS)\\b")
    private val FILLER = Regex("(?i)^[\\s:,\\-–—]*(?:(?:on|at|the|of|this|by)\\s+)*(?:midnight\\s+(?:on\\s+)?|11:59\\s*(?:pm|p\\.m\\.)\\s+(?:on\\s+)?)?")
    private val TIME = Regex("(?i)\\b(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.)|\\b(midnight|noon)\\b")

    private val STANDALONE_DURATION = Regex(
        "(?i)\\b(\\d{1,3})\\s*(hours?|hrs?)\\s+only\\b|\\b(?:next|only|for)\\s+(\\d{1,3})\\s*(hours?|hrs?|days?)(?:\\s+only)?\\b|" +
            "\\b(\\d{1,3})[-\\s](hour|day)\\s+(?:sale|flash|offer|deal|event|only)\\b",
    )
    private val TODAY_ONLY = Regex("(?i)\\b(today\\s+only|one\\s+day\\s+only|24\\s*-?\\s*hour\\s+(?:sale|flash)|ends\\s+at\\s+midnight|tonight\\s+only)\\b")
    private val WEEKEND_ONLY = Regex("(?i)\\b(this\\s+weekend\\s+only|weekend\\s+only|this\\s+weekend)\\b")

    private val US_STYLE_ZONES = Regex("^(America/(New_York|Chicago|Denver|Los_Angeles|Phoenix|Anchorage|Detroit|Boise|Juneau|Indiana/.*|Kentucky/.*|North_Dakota/.*|Toronto|Vancouver|Edmonton|Winnipeg|Halifax|St_Johns|Regina|Montreal)|US/.*|Pacific/Honolulu|Asia/Manila)$")

    fun findAll(text: String, receivedAt: Instant, zone: ZoneId): List<Found> {
        val out = ArrayList<Found>()
        for (m in TRIGGER.findAll(text)) {
            val windowStart = m.range.last + 1
            val window = text.substring(windowStart, minOf(text.length, windowStart + 70))
            parseAfterTrigger(window, receivedAt, zone)?.let { out.add(Found(m.range.first, it, text.substring(m.range.first, minOf(text.length, windowStart + 30)))) }
        }
        for (m in STANDALONE_DURATION.findAll(text)) {
            val n = (m.groups[1] ?: m.groups[3] ?: m.groups[5])?.value?.toLongOrNull() ?: continue
            val unit = (m.groups[2] ?: m.groups[4] ?: m.groups[6])!!.value.lowercase()
            val d = if (unit.startsWith("d")) Duration.ofDays(n) else Duration.ofHours(n)
            if (n in 1..720) out.add(Found(m.range.first, receivedAt.plus(d), m.value))
        }
        for (m in TODAY_ONLY.findAll(text)) out.add(Found(m.range.first, endOfDay(receivedAt.atZone(zone).toLocalDate(), zone), m.value))
        for (m in WEEKEND_ONLY.findAll(text)) {
            val sunday = receivedAt.atZone(zone).toLocalDate().with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
            out.add(Found(m.range.first, endOfDay(sunday, zone), m.value))
        }
        val earliestValid = receivedAt.minus(Duration.ofHours(1))
        val latestValid = receivedAt.plus(Duration.ofDays(400))
        return out.filter { it.at.isAfter(earliestValid) && it.at.isBefore(latestValid) }
            .distinctBy { it.position }
            .sortedBy { it.position }
    }

    fun earliest(text: String, receivedAt: Instant, zone: ZoneId): Instant? = findAll(text, receivedAt, zone).minByOrNull { it.at }?.at

    /** Finds the expiry nearest to [position] (preferring ones after it), within [maxDistance] chars. */
    fun nearest(found: List<Found>, position: Int, maxDistance: Int = 600): Instant? =
        found.filter { kotlin.math.abs(it.position - position) <= maxDistance }
            .minByOrNull { val d = it.position - position; if (d >= 0) d else -d * 2 }
            ?.at

    private fun parseAfterTrigger(rawWindow: String, receivedAt: Instant, zone: ZoneId): Instant? {
        val filler = FILLER.find(rawWindow)?.value.orEmpty()
        val window = rawWindow.substring(filler.length)
        val midnightInFiller = filler.contains("midnight", true) || filler.contains("11:59", true)
        val received = receivedAt.atZone(zone)
        val today = received.toLocalDate()

        REL_DAY.find(window)?.let { m ->
            val day = if (m.groupValues[1].equals("tomorrow", true)) today.plusDays(1) else today
            return withTime(day, window.substring(m.range.last + 1), zone, midnightInFiller)
        }
        IN_DURATION.find(window)?.let { m ->
            val n = when (val v = m.groupValues[1].lowercase()) { "one" -> 1L; "two" -> 2L; "three" -> 3L; else -> v.toLong() }
            return if (m.groupValues[2].startsWith("d", true)) receivedAt.plus(Duration.ofDays(n)) else receivedAt.plus(Duration.ofHours(n))
        }
        ISO.find(window)?.let { m ->
            val d = runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull() ?: return null
            return withTime(d, window.substring(m.range.last + 1), zone, midnightInFiller)
        }
        MONTH_DAY.find(window)?.let { m ->
            val d = dateOf(today, monthNum(m.groupValues[1]), m.groupValues[2].toInt(), m.groupValues[3].toIntOrNull()) ?: return null
            return withTime(d, window.substring(m.range.last + 1), zone, midnightInFiller)
        }
        DAY_MONTH.find(window)?.let { m ->
            val d = dateOf(today, monthNum(m.groupValues[2]), m.groupValues[1].toInt(), m.groupValues[3].toIntOrNull()) ?: return null
            return withTime(d, window.substring(m.range.last + 1), zone, midnightInFiller)
        }
        NUMERIC.find(window)?.let { m ->
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            val monthFirst = when {
                a > 12 -> false
                b > 12 -> true
                else -> US_STYLE_ZONES.matches(zone.id)
            }
            val (month, day) = if (monthFirst) a to b else b to a
            val year = m.groupValues[3].takeIf { it.isNotEmpty() }?.toInt()?.let { if (it < 100) 2000 + it else it }
            val d = dateOf(today, month, day, year) ?: return null
            return withTime(d, window.substring(m.range.last + 1), zone, midnightInFiller)
        }
        WEEKDAY.find(window)?.let { m ->
            val dow = weekday(m.groupValues[1]) ?: return null
            var d = today.with(TemporalAdjusters.nextOrSame(dow))
            if (m.value.lowercase().startsWith("next") && d == today) d = d.plusWeeks(1)
            return withTime(d, window.substring(m.range.last + 1), zone, midnightInFiller)
        }
        if (midnightInFiller) return endOfDay(today, zone)
        return null
    }

    private fun withTime(date: LocalDate, rest: String, zone: ZoneId, midnight: Boolean): Instant {
        if (!midnight) {
            TIME.find(rest.take(25))?.let { t ->
                when {
                    t.groups[4] != null -> return if (t.groupValues[4].equals("noon", true)) date.atTime(12, 0).atZone(zone).toInstant() else endOfDay(date, zone)
                    else -> {
                        var h = t.groupValues[1].toInt()
                        val min = t.groupValues[2].toIntOrNull() ?: 0
                        val pm = t.groupValues[3].lowercase().startsWith("p")
                        if (h in 1..12 && min in 0..59) {
                            if (pm && h != 12) h += 12
                            if (!pm && h == 12) h = 0
                            return date.atTime(h, min).atZone(zone).toInstant()
                        }
                    }
                }
            }
        }
        return endOfDay(date, zone)
    }

    private fun endOfDay(date: LocalDate, zone: ZoneId): Instant = date.atTime(LocalTime.of(23, 59, 59)).atZone(zone).toInstant()

    private fun dateOf(today: LocalDate, month: Int, day: Int, year: Int?): LocalDate? {
        if (month !in 1..12 || day !in 1..31) return null
        if (year != null) return runCatching { LocalDate.of(year, month, day) }.getOrNull()
        val thisYear = runCatching { LocalDate.of(today.year, month, day) }.getOrNull() ?: return null
        // A year-less date months in the past refers to next year ("Jan 5" sent in December); one that passed
        // recently is just stale and gets filtered out as expired.
        return if (thisYear.isBefore(today.minusDays(60))) runCatching { LocalDate.of(today.year + 1, month, day) }.getOrNull() else thisYear
    }

    private fun monthNum(s: String): Int = when (s.lowercase().take(3)) {
        "jan" -> 1; "feb" -> 2; "mar" -> 3; "apr" -> 4; "may" -> 5; "jun" -> 6
        "jul" -> 7; "aug" -> 8; "sep" -> 9; "oct" -> 10; "nov" -> 11; else -> 12
    }

    private fun weekday(s: String): DayOfWeek? = when (s.lowercase().take(3)) {
        "mon" -> DayOfWeek.MONDAY; "tue" -> DayOfWeek.TUESDAY; "wed" -> DayOfWeek.WEDNESDAY; "thu" -> DayOfWeek.THURSDAY
        "fri" -> DayOfWeek.FRIDAY; "sat" -> DayOfWeek.SATURDAY; "sun" -> DayOfWeek.SUNDAY; else -> null
    }
}
