package com.discounteer.extract

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant
import java.time.ZoneId

private val SYDNEY: ZoneId = ZoneId.of("Australia/Sydney")
private val RECEIVED: Instant = Instant.parse("2026-11-26T22:00:00Z") // Fri 27 Nov 09:00 Sydney

private fun email(subject: String, html: String? = null, text: String? = null, unsub: Boolean = true, fromName: String = "Acme Outdoors") = EmailInput(
    subject = subject, fromAddress = "news@acme.example", fromName = fromName, text = text, html = html, receivedAt = RECEIVED,
    zone = SYDNEY, listUnsubscribe = if (unsub) "<https://acme.example/unsub?u=1>, <mailto:unsub@acme.example>" else null,
)

class HeuristicExtractorSpec : FunSpec({

    test("welcome code with percent off is an exclusive coupon with expiry and CTA link") {
        val html = """
            <html><body>
              <h1>Thanks for signing up!</h1>
              <p>As a welcome gift, here's 15% off your first order.</p>
              <p>Use code <strong>WELCOME15</strong> at checkout. Expires 6 December.</p>
              <a href="https://acme.example/shop?utm=x">Shop now</a>
              <a href="https://acme.example/unsub?u=1">Unsubscribe</a>
            </body></html>
        """.trimIndent()
        val ex = HeuristicExtractor.extract(email("Welcome to Acme", html))
        ex.isPromotional.shouldBeTrue()
        ex.deals shouldHaveSize 1
        val d = ex.deals.single()
        d.kind shouldBe DealKind.COUPON
        d.code shouldBe "WELCOME15"
        d.percentOff shouldBe 15.0
        d.title shouldBe "15% off"
        d.isExclusive.shouldBeTrue()
        d.url shouldBe "https://acme.example/shop?utm=x"
        d.expiresAt shouldBe Instant.parse("2026-12-06T12:59:59Z") // 23:59:59 AEDT
        d.confidence shouldBeGreaterThan 0.8
    }

    test("public sitewide sale with no code needed is not exclusive") {
        val html = "<p>Our Black Friday sale is here: 30% off sitewide, no code needed. Ends Monday.</p><a href='https://acme.example/sale'>Shop the sale</a>"
        val ex = HeuristicExtractor.extract(email("Black Friday: 30% off everything", html))
        val d = ex.deals.single()
        d.kind shouldBe DealKind.PERCENT_OFF
        d.code.shouldBeNull()
        d.isExclusive.shouldBeFalse()
        d.exclusivityReason shouldContain "no code needed"
    }

    test("subscriber-only private sale without a code is exclusive") {
        val ex = HeuristicExtractor.extract(email("Your VIP early access starts now", "<p>Subscribers only: early access to our private sale. Up to 40% off.</p>"))
        val d = ex.deals.single()
        d.title shouldBe "Up to 40% off"
        d.isExclusive.shouldBeTrue()
    }

    test("personalised single-use code scores higher than a generic campaign code") {
        val personal = HeuristicExtractor.extract(email("A gift for you", "<p>Your unique code: <b>X7KQ-29PL-88</b> gives you ${'$'}20 off. Single-use.</p>")).deals.single()
        personal.code shouldBe "X7KQ-29PL-88"
        personal.amountOff shouldBe 20.0
        personal.currency shouldBe "$"
        personal.exclusivityReason shouldContain "personalised"
        val generic = HeuristicExtractor.extract(email("Sale", "<p>Use code SAVE20 for 20% off.</p>")).deals.single()
        (personal.exclusivityScore > generic.exclusivityScore).shouldBeTrue()
    }

    test("gift card bonus is a gift card deal") {
        val ex = HeuristicExtractor.extract(email("Bonus for members", "<p>Spend ${'$'}100 and receive a ${'$'}25 e-gift card. Members only, valid until 30/11.</p>"))
        val gift = ex.deals.first { it.kind == DealKind.GIFT_CARD }
        gift.amountOff shouldBe 25.0
        gift.title shouldContain "gift card"
        gift.isExclusive.shouldBeTrue()
        gift.expiresAt shouldBe Instant.parse("2026-11-30T12:59:59Z") // D/M in Sydney
    }

    test("multiple codes become multiple deals each paired with the nearest offer") {
        val html = """
            <p>Exclusive to our subscribers this weekend:</p>
            <p>Take 10% off with code TEN4U</p>
            <p>Spend over ${'$'}150? Get ${'$'}40 off with code BIG40X</p>
        """.trimIndent()
        val deals = HeuristicExtractor.extract(email("Two codes inside", html)).deals
        deals.map { it.code } shouldContainExactlyInAnyOrder listOf("TEN4U", "BIG40X")
        deals.first { it.code == "TEN4U" }.percentOff shouldBe 10.0
        deals.first { it.code == "BIG40X" }.amountOff shouldBe 40.0
    }

    test("styled code box is detected even without 'code:' adjacency") {
        val html = """
            <p>Here's your coupon for 25% off</p>
            <table><tr><td style="border:2px dashed #000;letter-spacing:3px">JOLLY25</td></tr></table>
        """.trimIndent()
        HeuristicExtractor.extract(email("Holiday coupon", html)).deals.single().code shouldBe "JOLLY25"
    }

    test("words after 'code' are not mistaken for codes") {
        val ex = HeuristicExtractor.extract(email("Sale", "<p>Discount applied at checkout, no promo code required. Enter code at checkout. 20% off.</p>"))
        ex.deals.all { it.code == null }.shouldBeTrue()
    }

    test("transactional emails produce no deals") {
        val ex = HeuristicExtractor.extract(email("Your order #12345 has shipped", "<p>Use code THANKS10 on your next order</p>"))
        ex.isTransactional.shouldBeTrue()
        ex.deals.shouldBeEmpty()
    }

    test("plain newsletter with no offer produces no deals") {
        HeuristicExtractor.extract(email("This week's stories", text = "Read about our new store opening and meet the team.")).deals.shouldBeEmpty()
    }

    test("double opt-in confirmation email is flagged") {
        val ex = HeuristicExtractor.extract(
            email("Please confirm your subscription", "<p>Click below to confirm your email address.</p><a href='https://list.example/c?id=9'>Confirm subscription</a>", unsub = false),
        )
        ex.isConfirmation.shouldBeTrue()
    }

    test("plain-text emails work too") {
        val ex = HeuristicExtractor.extract(email("Birthday treat", text = "Happy birthday! Here is a free gift with any purchase. Use code BDAY2026 before Sunday.\nhttps://acme.example/redeem"))
        val d = ex.deals.single()
        d.code shouldBe "BDAY2026"
        d.isExclusive.shouldBeTrue()
        d.url shouldBe "https://acme.example/redeem"
        d.expiresAt.shouldNotBeNull()
    }

    test("emails without list headers or unsubscribe text get lower confidence") {
        val withList = HeuristicExtractor.extract(email("Deal", "<p>20% off with code ABC123</p>")).deals.single()
        val without = HeuristicExtractor.extract(email("Deal", "<p>20% off with code ABC123</p>", unsub = false)).deals.single()
        (withList.confidence > without.confidence).shouldBeTrue()
    }

    test("free shipping alone yields a low-confidence deal") {
        val d = HeuristicExtractor.extract(email("Free shipping this week", "<p>Enjoy free shipping on all orders.</p>")).deals.single()
        d.kind shouldBe DealKind.FREE_SHIPPING
        (d.confidence < 0.6).shouldBeTrue()
    }

    test("code plausibility rules") {
        HeuristicExtractor.isPlausibleCode("SAVE20").shouldBeTrue()
        HeuristicExtractor.isPlausibleCode("X7KQ-29PL").shouldBeTrue()
        HeuristicExtractor.isPlausibleCode("CHECKOUT").shouldBeFalse()
        HeuristicExtractor.isPlausibleCode("2026").shouldBeFalse()
        HeuristicExtractor.isPlausibleCode("123").shouldBeFalse()
        HeuristicExtractor.isPlausibleCode("lowercase").shouldBeFalse()
        HeuristicExtractor.isPlausibleCode("1234567").shouldBeTrue()
    }

    test("regression: codes pair with the offer on their own line, and 'expire' is a trigger") {
        val html = "<p>Exclusive to our email list this weekend:</p><p>Take 10% off headphones with code HEAR10</p>" +
            "<p>Spend over ${'$'}300? Get ${'$'}50 off with code ORBIT50X. Both expire 4 December.</p>"
        val deals = HeuristicExtractor.extract(email("Two codes inside", html)).deals
        deals.first { it.code == "HEAR10" }.percentOff shouldBe 10.0
        deals.first { it.code == "ORBIT50X" }.amountOff shouldBe 50.0
        deals.first { it.code == "ORBIT50X" }.expiresAt shouldBe Instant.parse("2026-12-04T12:59:59Z")
    }

    test("regression: an offer repeated in subject and body is one deal") {
        val ex = HeuristicExtractor.extract(email("Members: spend ${'$'}50, get a ${'$'}10 gift card", "<p>Spend ${'$'}50 and receive a ${'$'}10 e-gift card. Members only.</p>"))
        ex.deals shouldHaveSize 1
        ex.deals.single().kind shouldBe DealKind.GIFT_CARD
    }

    test("mixed-case codes are normalised to upper case") {
        HeuristicExtractor.extract(email("Code inside", "<p>Use code Summer24 for 10% off</p>")).deals.single().code shouldBe "SUMMER24"
    }
})

class ExclusivitySpec : FunSpec({
    test("generic campaign codes are not considered personal") {
        Exclusivity.looksPersonal("WELCOME15").shouldBeFalse()
        Exclusivity.looksPersonal("BF2025").shouldBeFalse()
        Exclusivity.looksPersonal("Q7X2-KP91").shouldBeTrue()
    }
    test("negative public signals reduce the score") {
        val r = Exclusivity.score("Sitewide sale, prices as marked, everyone welcome")
        r.score shouldBe 0
        r.isExclusive.shouldBeFalse()
    }
})
