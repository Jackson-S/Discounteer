package com.discounteer.extract

import io.kotest.core.spec.style.FunSpec
import io.kotest.datatest.withData
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class ExpiryParserSpec : FunSpec({
    val syd = ZoneId.of("Australia/Sydney")
    val ny = ZoneId.of("America/New_York")
    // Friday 27 November 2026, 09:00 in Sydney
    val received = LocalDateTime.of(2026, 11, 27, 9, 0).atZone(syd).toInstant()
    fun local(y: Int, mo: Int, d: Int, h: Int = 23, mi: Int = 59, s: Int = 59, z: ZoneId = syd): Instant =
        LocalDateTime.of(y, mo, d, h, mi, s).atZone(z).toInstant()

    data class Case(val text: String, val expected: Instant?) {
        override fun toString() = text
    }

    context("phrases parsed relative to a Sydney Friday morning") {
        withData(
            Case("Offer expires 6 December", local(2026, 12, 6)),
            Case("Valid until Dec 6th, 2026", local(2026, 12, 6)),
            Case("Sale ends Sunday", local(2026, 11, 29)),
            Case("ends this Sunday at 11:59pm", local(2026, 11, 29, 23, 59, 0)),
            Case("Hurry, ends tonight!", local(2026, 11, 27)),
            Case("Ends at midnight", local(2026, 11, 27)),
            Case("offer ends tomorrow at 9am", local(2026, 11, 28, 9, 0, 0)),
            Case("expires 30/11", local(2026, 11, 30)),
            Case("expires 02/12/26", local(2026, 12, 2)),
            Case("use by 2026-12-24", local(2026, 12, 24)),
            Case("valid through Jan 5", local(2027, 1, 5)),
            Case("48 hours only", received.plusSeconds(48 * 3600)),
            Case("ends in 3 days", received.plusSeconds(3 * 86400)),
            Case("Today only: 20% off", local(2026, 11, 27)),
            Case("This weekend only", local(2026, 11, 29)),
            Case("Ends at midnight Sunday", local(2026, 11, 29)),
            Case("Expires 1 November", null), // in the past
            Case("Buy before you fly", null),
            Case("Delivered by our friendly team", null),
        ) { (text, expected) ->
            ExpiryParser.earliest(text, received, syd) shouldBe expected
        }
    }

    test("numeric dates are month-first in US time zones") {
        val nyReceived = LocalDateTime.of(2026, 11, 27, 9, 0).atZone(ny).toInstant()
        ExpiryParser.earliest("expires 12/05", nyReceived, ny) shouldBe local(2026, 12, 5, z = ny)
        ExpiryParser.earliest("expires 12/05", received, syd) shouldBe local(2027, 5, 12) // 12 May, next year
    }

    test("an unambiguous day > 12 wins regardless of zone") {
        val nyReceived = LocalDateTime.of(2026, 11, 27, 9, 0).atZone(ny).toInstant()
        ExpiryParser.earliest("expires 30/11", nyReceived, ny) shouldBe local(2026, 11, 30, z = ny)
    }

    test("nearest picks the expiry closest after a position") {
        val text = "Code A ends Sunday. Lots of text in between here. Code B expires 15 December."
        val found = ExpiryParser.findAll(text, received, syd)
        ExpiryParser.nearest(found, text.indexOf("Code B")) shouldBe local(2026, 12, 15)
        ExpiryParser.nearest(found, 0) shouldBe local(2026, 11, 29)
    }

    test("garbage does not crash") {
        ExpiryParser.earliest("ends 99/99/99 and until 31/02", received, syd).shouldBeNull()
    }
})
