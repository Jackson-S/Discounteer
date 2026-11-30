package com.discounteer.roundup

import com.discounteer.repo.Deal
import com.discounteer.repo.RoundupSettings
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale

object Schedule {
    /** The next time a round-up should run strictly after [after], evaluated in the user's [zone] (DST-safe). */
    fun next(s: RoundupSettings, after: Instant, zone: ZoneId): Instant {
        val now = after.atZone(zone)
        return when (s.frequency) {
            "hours" -> now.truncatedTo(ChronoUnit.HOURS).plusHours(s.intervalHours.coerceIn(1, 168).toLong()).toInstant()
            "weekly" -> {
                val dow = DayOfWeek.of(s.dayOfWeek.coerceIn(1, 7))
                var c = now.with(TemporalAdjusters.nextOrSame(dow)).withHour(s.hourOfDay).truncatedTo(ChronoUnit.HOURS)
                if (!c.isAfter(now)) c = c.plusWeeks(1)
                c.toInstant()
            }
            "monthly" -> {
                var c = now.withDayOfMonth(s.dayOfMonth.coerceIn(1, 28)).withHour(s.hourOfDay).truncatedTo(ChronoUnit.HOURS)
                if (!c.isAfter(now)) c = c.plusMonths(1)
                c.toInstant()
            }
            "custom" -> nextCustom(s, now) ?: now.plusDays(1).toInstant()
            else -> { // daily
                var c = now.withHour(s.hourOfDay).truncatedTo(ChronoUnit.HOURS)
                if (!c.isAfter(now)) c = c.plusDays(1)
                c.toInstant()
            }
        }
    }

    /** Earliest chosen weekday + time strictly after [now]; DST gaps resolve to the next valid instant. */
    private fun nextCustom(s: RoundupSettings, now: java.time.ZonedDateTime): Instant? {
        val days = s.customDays.filter { it in 1..7 }.toSet()
        val times = s.customTimes.sorted()
        if (days.isEmpty() || times.isEmpty()) return null
        for (offset in 0..7) {
            val date = now.toLocalDate().plusDays(offset.toLong())
            if (date.dayOfWeek.value !in days) continue
            for (t in times) {
                val candidate = java.time.ZonedDateTime.of(date, t, now.zone)
                if (candidate.isAfter(now)) return candidate.toInstant()
            }
        }
        return null
    }

    fun describeDays(days: List<Int>): String {
        val set = days.filter { it in 1..7 }.toSortedSet()
        return when (set) {
            (1..7).toSortedSet() -> "every day"
            (1..5).toSortedSet() -> "weekdays"
            sortedSetOf(6, 7) -> "weekends"
            else -> set.joinToString(", ") { DayOfWeek.of(it).name.lowercase().replaceFirstChar { c -> c.uppercase() }.take(3) }
        }
    }

    fun describe(s: RoundupSettings): String {
        val h = String.format(Locale.ROOT, "%02d:00", s.hourOfDay)
        return when (s.frequency) {
            "custom" -> {
                val times = s.customTimes.sorted().map { it.toString() }
                val t = if (times.size <= 1) times.joinToString() else times.dropLast(1).joinToString(", ") + " and " + times.last()
                "${describeDays(s.customDays)} at $t"
            }
            "hours" -> if (s.intervalHours == 1) "every hour" else "every ${s.intervalHours} hours"
            "weekly" -> "weekly on ${DayOfWeek.of(s.dayOfWeek).name.lowercase().replaceFirstChar { it.uppercase() }} at $h"
            "monthly" -> "monthly on day ${s.dayOfMonth} at $h"
            else -> "daily at $h"
        }
    }
}

object RoundupRenderer {
    data class Rendered(val subject: String, val html: String, val text: String)

    fun render(
        newDeals: List<Deal>, expiring: List<Deal>, zone: ZoneId, publicUrl: String, now: Instant, scheduleText: String,
        ozb: List<com.discounteer.ozb.OzbMatch> = emptyList(),
    ): Rendered {
        val total = newDeals.size
        val exclusive = newDeals.count { it.isExclusive }
        val subject = when {
            total == 0 && expiring.isEmpty() && ozb.isNotEmpty() -> "🔎 ${ozb.size} OzBargain match${if (ozb.size == 1) "" else "es"}"
            total == 0 && expiring.isNotEmpty() -> "⏳ ${expiring.size} deal${s(expiring.size)} expiring soon"
            total == 0 -> "No new deals this time"
            exclusive > 0 -> "🏷️ $total new deal${s(total)} ($exclusive exclusive)"
            else -> "🏷️ $total new deal${s(total)}"
        }
        val html = buildString {
            append("""<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>""")
            append(esc(subject)).append("</title></head>")
            append("""<body style="margin:0;padding:0;background:#eceff3;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif;color:#1d2433">""")
            append("""<table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="background:#eceff3"><tr><td align="center" style="padding:24px 12px">""")
            append("""<table role="presentation" width="600" cellpadding="0" cellspacing="0" style="max-width:600px;width:100%">""")
            append("""<tr><td style="padding:8px 4px 20px"><div style="font-size:24px;font-weight:800;letter-spacing:-0.5px">Discounteer round-up</div>""")
            append("""<div style="font-size:15px;color:#687083;margin-top:6px">""").append(esc(headline(total, exclusive, expiring.size))).append("</div></td></tr>")
            newDeals.forEach { append(card(it, zone, publicUrl, now)) }
            if (expiring.isNotEmpty()) {
                append("""<tr><td style="padding:22px 4px 8px;font-size:16px;font-weight:800;color:#c0321f">Expiring before your next round-up</td></tr>""")
                expiring.forEach { append(card(it, zone, publicUrl, now)) }
            }
            if (ozb.isNotEmpty()) {
                append("""<tr><td style="padding:22px 4px 8px;font-size:16px;font-weight:800">OzBargain matches</td></tr>""")
                ozb.forEach { append(ozbRow(it, zone, now)) }
            }
            append("""<tr><td style="padding:20px 4px;font-size:12px;color:#687083">You get this round-up """).append(esc(scheduleText))
            append(""". <a href="""").append(esc("$publicUrl/roundup")).append("""" style="color:#687083">Change round-up settings</a> &nbsp; <a href="""")
            append(esc("$publicUrl/")).append("""" style="color:#687083">Open Discounteer</a></td></tr>""")
            append("</table></td></tr></table></body></html>")
        }
        val text = buildString {
            appendLine("Discounteer round-up: ${headline(total, exclusive, expiring.size)}")
            appendLine()
            newDeals.forEach { appendLine(textLine(it, zone, now)) }
            if (expiring.isNotEmpty()) {
                appendLine(); appendLine("Expiring before your next round-up:")
                expiring.forEach { appendLine(textLine(it, zone, now)) }
            }
            if (ozb.isNotEmpty()) {
                appendLine(); appendLine("OzBargain matches:")
                ozb.forEach { m ->
                    appendLine("• ${m.item.title} (${m.watchName}; ${m.item.netVotes} votes)")
                    appendLine("  ${m.item.link}")
                }
            }
            appendLine(); appendLine("Manage round-ups: $publicUrl/roundup")
        }
        return Rendered(subject, html, text)
    }

    private fun ozbRow(m: com.discounteer.ozb.OzbMatch, zone: ZoneId, now: Instant): String = buildString {
        val i = m.item
        append("""<tr><td style="padding:5px 0"><table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="background:#ffffff;border-radius:12px;border:1.5px solid #d6dbe3"><tr>""")
        if (i.image != null) {
            append("""<td width="76" valign="top" style="padding:12px 0 12px 12px"><img src="""").append(esc(i.image))
            append("""" width="64" height="64" alt="" style="display:block;border-radius:8px;object-fit:cover"></td>""")
        }
        append("""<td valign="top" style="padding:12px 14px">""")
        append("""<a href="""").append(esc(i.link)).append("""" style="color:#1d2433;font-weight:700;font-size:14px;line-height:1.35;text-decoration:none">""").append(esc(i.title)).append("</a>")
        append("""<div style="margin-top:6px;font-size:12px;color:#687083">""")
        append(esc(m.watchName)).append(" &nbsp; ").append(i.netVotes).append(" votes")
        i.expiresAt?.let { append(" &nbsp; Expires ").append(esc(formatExpiry(it, zone, now))) }
        append("</div></td></tr></table></td></tr>")
    }

    private fun headline(total: Int, exclusive: Int, expiring: Int) = buildString {
        append(if (total == 0) "No new deals" else "$total new deal${s(total)}")
        if (exclusive > 0) append(", $exclusive subscriber-exclusive")
        if (expiring > 0) append(", $expiring expiring soon")
    }

    /** One deal as a tear-off coupon: offer on the left, perforated stub with the code on the right. */
    private fun card(d: Deal, zone: ZoneId, publicUrl: String, now: Instant): String = buildString {
        val stubBg = if (d.isExclusive) "#ffd93b" else "#ffffff"
        append("""<tr><td style="padding:6px 0"><table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="background:#ffffff;border-radius:12px;border:2px solid #1d2433">""")
        append("""<tr><td valign="top" style="padding:16px 18px">""")
        append("""<div style="font-size:13px;color:#3a4256;font-weight:600">""").append(esc(d.senderName.ifBlank { d.senderAddress }))
        if (d.isExclusive) append(""" &nbsp;<span style="font-weight:700;font-size:11px;color:#1d2433;background:#ffd93b;border-radius:99px;padding:1px 8px">Subscriber exclusive</span>""")
        append("</div>")
        append("""<div style="font-size:20px;font-weight:800;margin:4px 0 4px;letter-spacing:-0.3px">""").append(esc(d.title)).append("</div>")
        if (d.description.isNotBlank()) append("""<div style="font-size:13px;color:#3a4256;line-height:1.45">""").append(esc(d.description)).append("</div>")
        append("""<div style="margin-top:12px;font-size:13px;color:#3a4256">""")
        d.expiresAt?.let { append("""<span style="font-weight:700">Expires """).append(esc(formatExpiry(it, zone, now))).append("</span> &nbsp; ") }
        d.url?.let { append("""<a href="""").append(esc(it)).append("""" style="color:#0e7a5c;font-weight:700">Shop the deal</a> &nbsp; """) }
        append("""<a href="""").append(esc("$publicUrl/emails/${d.emailId}")).append("""" style="color:#3a4256">View email</a>""")
        append("</div></td>")
        if (d.code != null) {
            append("""<td valign="middle" align="center" width="150" style="border-left:2px dashed #1d2433;padding:12px;background:$stubBg;border-radius:0 10px 10px 0">""")
            append("""<div style="font-size:11px;color:#3a4256;margin-bottom:4px">Code</div>""")
            append("""<div style="font-family:'SFMono-Regular',Menlo,Consolas,monospace;font-size:17px;font-weight:700;letter-spacing:1px;word-break:break-all">""")
            append(esc(d.code)).append("</div></td>")
        }
        append("</tr></table></td></tr>")
    }

    private fun textLine(d: Deal, zone: ZoneId, now: Instant) = buildString {
        append("• ").append(d.senderName.ifBlank { d.senderAddress }).append(": ").append(d.title)
        if (d.isExclusive) append(" [exclusive]")
        d.code?.let { append(" - code ").append(it) }
        d.expiresAt?.let { append(" - expires ").append(formatExpiry(it, zone, now)) }
        d.url?.let { append("\n  ").append(it) }
    }

    fun formatExpiry(at: Instant, zone: ZoneId, now: Instant): String {
        val left = Duration.between(now, at)
        val z = at.atZone(zone)
        return when {
            left.isNegative -> "expired"
            left.toHours() < 24 -> "in ${maxOf(1, left.toHours())}h (" + z.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)) + ")"
            else -> z.format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH))
        }
    }

    private fun s(n: Int) = if (n == 1) "" else "s"

    fun esc(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '<' -> append("&lt;"); '>' -> append("&gt;"); '&' -> append("&amp;"); '"' -> append("&quot;"); '\'' -> append("&#39;")
            else -> append(c)
        }
    }
}
