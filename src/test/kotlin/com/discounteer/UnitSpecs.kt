package com.discounteer

import com.discounteer.engage.EngagementPlanner
import com.discounteer.engage.UrlGuard
import com.discounteer.extract.HtmlContent
import com.discounteer.repo.Deal
import com.discounteer.repo.RoundupSettings
import com.discounteer.roundup.RoundupRenderer
import com.discounteer.roundup.Schedule
import com.discounteer.security.Passwords
import com.discounteer.security.SecretBox
import com.discounteer.security.Tokens
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import java.net.InetAddress
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.random.Random

class CryptoSpec : FunSpec({
    test("secret box round-trips and uses a fresh IV each time") {
        val box = SecretBox("a-very-secret-key-123")
        checkAll(50, Arb.string(0..200)) { s -> box.decrypt(box.encrypt(s)) shouldBe s }
        box.encrypt("same") shouldNotBe box.encrypt("same")
    }
    test("decrypting with the wrong key fails") {
        val ct = SecretBox("key-number-one-xxxx").encrypt("hunter2")
        shouldThrow<Exception> { SecretBox("key-number-two-xxxx").decrypt(ct) }
    }
    test("password hashing verifies only the right password") {
        val h = Passwords.hash("correct horse battery")
        Passwords.verify("correct horse battery", h).shouldBeTrue()
        Passwords.verify("wrong", h).shouldBeFalse()
        Passwords.verify("x", "garbage").shouldBeFalse()
    }
    test("tokens are unique and hash deterministically") {
        val t = Tokens.newToken()
        t shouldNotBe Tokens.newToken()
        Tokens.hash(t).contentEquals(Tokens.hash(t)).shouldBeTrue()
    }
})

class ConfigSpec : FunSpec({
    test("postgres URLs are converted to JDBC with credentials") {
        val (jdbc, u, p) = Config.normaliseDatabaseUrl("postgres://disc:p%40ss@db:5433/discounteer?sslmode=disable")
        jdbc shouldBe "jdbc:postgresql://db:5433/discounteer?sslmode=disable"
        u shouldBe "disc"
        p shouldBe "p@ss"
    }
    test("APP_SECRET is required") {
        shouldThrow<IllegalStateException> { Config.fromEnv(mapOf()) }
        Config.fromEnv(mapOf("APP_SECRET" to "0123456789abcdef")).port shouldBe 8080
    }
})

class UrlGuardSpec : FunSpec({
    fun guard(vararg ips: String) = UrlGuard(false) { ips.map { InetAddress.getByName(it) } }
    test("public addresses pass") { guard("93.184.216.34").check(URI("https://example.com/x")).shouldBeNull() }
    test("private, loopback, link-local, CGNAT and ULA addresses are blocked") {
        for (ip in listOf("127.0.0.1", "10.0.0.5", "192.168.1.1", "172.20.0.2", "169.254.169.254", "100.64.0.1", "::1", "fd00::1", "::ffff:192.168.0.1")) {
            guard(ip).check(URI("http://evil.example/")) shouldBe "private address"
        }
    }
    test("non-http schemes and localhost are blocked") {
        guard("93.184.216.34").check(URI("ftp://example.com/")) shouldBe "unsupported scheme"
        guard("93.184.216.34").check(URI("http://localhost:8080/")) shouldBe "private host"
    }
    test("allowPrivate disables the check") { UrlGuard(true).check(URI("http://127.0.0.1/")).shouldBeNull() }
})

class EngagementPlannerSpec : FunSpec({
    val now = Instant.parse("2026-11-27T00:00:00Z")
    val content = HtmlContent.parse(
        """<a href="https://s.example/shop">Shop now</a><a href="https://s.example/new">New arrivals</a>
           <a href="https://s.example/unsubscribe">Unsubscribe</a><a href="https://s.example/prefs">Manage preferences</a>
           <img src="https://t.example/p.gif">""",
        null,
    )

    test("always opens, never clicks unsafe links, clicks happen after the open") {
        repeat(200) { seed ->
            val plan = EngagementPlanner.plan(now, now, content, null, false, true, 1.0, Random(seed))
            val open = plan.first { it.kind == "open" }
            open.at.isAfter(now).shouldBeTrue()
            (Duration.between(now, open.at) <= Duration.ofMinutes(91)).shouldBeTrue()
            val clicks = plan.filter { it.kind == "click" }
            clicks.map { it.url } shouldNotContain "https://s.example/unsubscribe"
            clicks.map { it.url } shouldNotContain "https://s.example/prefs"
            clicks.forEach { it.at.isAfter(open.at).shouldBeTrue() }
            clicks.map { it.url } shouldContain "https://s.example/shop" // CTA links preferred
        }
    }

    test("click probability 0 means opens only") {
        EngagementPlanner.plan(now, now, content, null, false, true, 0.0, Random(1)).map { it.kind } shouldBe listOf("open")
    }

    test("confirmation emails get the confirm link clicked, if allowed") {
        val c = HtmlContent.parse("""<a href="https://l.example/confirm?x=1">Confirm subscription</a>""", null)
        EngagementPlanner.plan(now, now, c, null, true, true, 0.5, Random(1)).single().let {
            it.kind shouldBe "confirm"; it.url shouldBe "https://l.example/confirm?x=1"
        }
        EngagementPlanner.plan(now, now, c, null, true, false, 0.5, Random(1)).shouldBeEmpty()
    }

    test("backlog emails are spread over hours") {
        val old = now.minus(Duration.ofDays(3))
        val delays = (0 until 100).map { EngagementPlanner.plan(now, old, content, null, false, true, 0.0, Random(it)).single().at }
        delays.maxOf { it }.isAfter(now.plus(Duration.ofHours(2))).shouldBeTrue()
    }
})

class ScheduleSpec : FunSpec({
    val syd = ZoneId.of("Australia/Sydney")
    fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) = LocalDateTime.of(y, mo, d, h, mi).atZone(syd).toInstant()
    val base = RoundupSettings(userId = 1)

    test("daily: later today or tomorrow") {
        Schedule.next(base.copy(hourOfDay = 18), at(2026, 11, 27, 9), syd) shouldBe at(2026, 11, 27, 18)
        Schedule.next(base.copy(hourOfDay = 8), at(2026, 11, 27, 9), syd) shouldBe at(2026, 11, 28, 8)
        Schedule.next(base.copy(hourOfDay = 9), at(2026, 11, 27, 9), syd) shouldBe at(2026, 11, 28, 9)
    }
    test("weekly picks the configured weekday") {
        // 27 Nov 2026 is a Friday; Monday = 1
        Schedule.next(base.copy(frequency = "weekly", dayOfWeek = 1, hourOfDay = 7), at(2026, 11, 27, 9), syd) shouldBe at(2026, 11, 30, 7)
        Schedule.next(base.copy(frequency = "weekly", dayOfWeek = 5, hourOfDay = 7), at(2026, 11, 27, 9), syd) shouldBe at(2026, 12, 4, 7)
    }
    test("hours interval") {
        Schedule.next(base.copy(frequency = "hours", intervalHours = 6), at(2026, 11, 27, 9, 25), syd) shouldBe at(2026, 11, 27, 15)
    }
    test("monthly") {
        Schedule.next(base.copy(frequency = "monthly", dayOfMonth = 1, hourOfDay = 8), at(2026, 11, 27, 9), syd) shouldBe at(2026, 12, 1, 8)
    }
    test("DST: daily 08:00 stays at 08:00 local across the April change") {
        val before = Schedule.next(base.copy(hourOfDay = 8), at(2027, 4, 3, 9), syd)
        before shouldBe at(2027, 4, 4, 8)
    }
    test("custom: chosen weekdays and several times a day") {
        val s = base.copy(frequency = "custom", customDays = listOf(1, 2, 3, 4, 5), customTimes = listOf(java.time.LocalTime.of(18, 30), java.time.LocalTime.of(7, 0)))
        // Friday 27 Nov 09:00 -> Friday 18:30; Friday 19:00 -> Monday 07:00
        Schedule.next(s, at(2026, 11, 27, 9), syd) shouldBe at(2026, 11, 27, 18, 30)
        Schedule.next(s, at(2026, 11, 27, 19), syd) shouldBe at(2026, 11, 30, 7)
        Schedule.next(s, at(2026, 11, 27, 18, 30), syd) shouldBe at(2026, 11, 30, 7) // strictly after
        Schedule.describe(s) shouldBe "weekdays at 07:00 and 18:30"
        Schedule.describe(s.copy(customDays = listOf(6, 7), customTimes = listOf(java.time.LocalTime.of(9, 0)))) shouldBe "weekends at 09:00"
        Schedule.describe(s.copy(customDays = listOf(1, 3, 5))) shouldBe "Mon, Wed, Fri at 07:00 and 18:30"
        // A single day a week wraps to next week
        Schedule.next(s.copy(customDays = listOf(5), customTimes = listOf(java.time.LocalTime.of(8, 0))), at(2026, 11, 27, 9), syd) shouldBe at(2026, 12, 4, 8)
    }
    test("custom: DST gap time still schedules (Sydney skips 02:00-03:00 on 4 Oct 2026)") {
        val s = base.copy(frequency = "custom", customDays = listOf(7), customTimes = listOf(java.time.LocalTime.of(2, 30)))
        val next = Schedule.next(s, at(2026, 10, 3, 12), syd)
        next shouldBe java.time.ZonedDateTime.of(java.time.LocalDate.of(2026, 10, 4), java.time.LocalTime.of(2, 30), syd).toInstant()
    }
    test("describe") {
        Schedule.describe(base.copy(frequency = "weekly", dayOfWeek = 1, hourOfDay = 7)) shouldBe "weekly on Monday at 07:00"
    }
})

class RoundupRendererSpec : FunSpec({
    val now = Instant.parse("2026-11-27T00:00:00Z")
    fun deal(id: Long, title: String, code: String?, exclusive: Boolean, exp: Instant?) = Deal(
        id, 1, 10 + id, 1, "coupon", title, "desc <b>", code, null, null, null, "https://s.example/?a=1&b=2", exp, exclusive, 70, "",
        0.9, "heuristic", "active", null, now, senderName = "Shop & Co", senderAddress = "s@s.example",
    )

    test("renders deals with escaping, codes and links") {
        val r = RoundupRenderer.render(
            listOf(deal(1, "20% off <script>", "SAVE20", true, now.plus(Duration.ofHours(5)))), emptyList(), ZoneId.of("UTC"),
            "https://d.example", now, "daily at 08:00",
        )
        r.subject shouldBe "🏷️ 1 new deal (1 exclusive)"
        r.html shouldContain "SAVE20"
        r.html shouldContain "20% off &lt;script&gt;"
        r.html shouldNotContain "<script>"
        r.html shouldContain "Shop &amp; Co"
        r.html shouldContain "https://s.example/?a=1&amp;b=2"
        r.html shouldContain "https://d.example/emails/11"
        r.text shouldContain "code SAVE20"
        r.text shouldContain "in 5h"
    }

    test("expiring section and empty subject") {
        RoundupRenderer.render(emptyList(), emptyList(), ZoneId.of("UTC"), "x", now, "daily").subject shouldBe "No new deals this time"
        val r = RoundupRenderer.render(emptyList(), listOf(deal(2, "Last chance", null, true, now.plus(Duration.ofHours(30)))), ZoneId.of("UTC"), "x", now, "daily")
        r.subject shouldContain "expiring soon"
        r.html shouldContain "Expiring before your next round-up"
    }
})
