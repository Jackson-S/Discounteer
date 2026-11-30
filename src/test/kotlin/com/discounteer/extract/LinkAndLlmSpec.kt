package com.discounteer.extract

import com.discounteer.extract.LinkClassifier.Kind
import io.kotest.core.spec.style.FunSpec
import io.kotest.datatest.withData
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant
import java.time.ZoneId

class LinkClassifierSpec : FunSpec({
    data class L(val url: String, val text: String, val kind: Kind) { override fun toString() = "$text -> $kind" }

    withData(
        L("https://shop.example/sale", "Shop now", Kind.CTA),
        L("https://shop.example/p/123", "Redeem your offer", Kind.CTA),
        L("https://shop.example/blog/post", "Our new store", Kind.CONTENT),
        L("https://shop.example/unsubscribe?id=1", "Click here", Kind.UNSAFE),
        L("https://shop.example/x", "Unsubscribe", Kind.UNSAFE),
        L("https://shop.example/x", "Manage your preferences", Kind.UNSAFE),
        L("https://shop.example/x", "Update your profile", Kind.UNSAFE),
        L("https://shop.example/x", "Log in to your account", Kind.UNSAFE),
        L("https://shop.example/preferences/abc", "Shop", Kind.UNSAFE),
        L("https://shop.example/x", "Privacy policy", Kind.UNSAFE),
        L("https://click.list-manage.com/unsubscribe?u=1", "Shop", Kind.UNSAFE),
        L("mailto:hi@shop.example", "Email us", Kind.UNSAFE),
        L("https://www.instagram.com/shop", "Instagram", Kind.IGNORE),
        L("https://apps.apple.com/app/123", "Get the app", Kind.IGNORE),
        L("https://list.example/confirm?id=9", "Confirm subscription", Kind.CONFIRM),
        L("https://list.example/c?id=9", "Yes, subscribe me", Kind.CONFIRM),
    ) { (url, text, kind) -> LinkClassifier.classify(url, text) shouldBe kind }

    test("links listed in List-Unsubscribe are always unsafe") {
        val unsub = LinkClassifier.unsubscribeUrls("<mailto:u@x.example>, <https://x.example/u/abc>")
        unsub shouldBe setOf("https://x.example/u/abc")
        LinkClassifier.classify("https://x.example/u/abc", "Shop now", unsub) shouldBe Kind.UNSAFE
    }

    test("redirect hop vetting") {
        LinkClassifier.isUnsafeUrl("https://esp.example/track?u=https%3A%2F%2Fshop.example%2Funsubscribe").shouldBeTrue()
        LinkClassifier.isUnsafeUrl("https://shop.example/collections/sale").shouldBeFalse()
    }
})

class HtmlContentSpec : FunSpec({
    test("extracts structured text, links, images and alt text; drops scripts and styles") {
        val c = HtmlContent.parse(
            """<html><head><style>.x{}</style></head><body><script>alert(1)</script>
               <div>Hello&nbsp;there</div><p>Line two</p>
               <a href="https://a.example/1"><img src="https://img.example/logo.png" alt="Shop the sale"></a>
               <img src="https://t.example/open.gif" width="1" height="1"><img src="cid:inline">
               </body></html>""",
            null,
        )
        c.text shouldContain "Hello there\n"
        c.text shouldContain "Line two"
        (c.text.contains("alert")).shouldBeFalse()
        c.links.single().text shouldBe "Shop the sale"
        c.images shouldBe listOf("https://img.example/logo.png", "https://t.example/open.gif")
    }

    test("plain text links are found") {
        HtmlContent.parse(null, "See https://a.example/x, and more.").links.single().url shouldBe "https://a.example/x"
    }
})

class LlmExtractorSpec : FunSpec({
    val input = EmailInput(
        "Members get 20% off", "news@shop.example", "Shop", null,
        "<p>Members only: 20% off with code MEMBER20 until 5 Dec.</p><a href='https://shop.example/go'>Shop now</a>",
        Instant.parse("2026-11-27T00:00:00Z"), ZoneId.of("Australia/Sydney"),
    )
    val content = HtmlContent.parse(input.html, null)
    val prompt = LlmExtractor.buildPrompt(input, content, 4000)

    test("prompt lists links by id and never exposes URLs") {
        prompt.linkIds shouldBe mapOf("L1" to "https://shop.example/go")
        prompt.user shouldContain "[L1] Shop now"
        (prompt.user.contains("https://shop.example/go")).shouldBeFalse()
    }

    test("parses fenced JSON after a think block, maps link ids and drops hallucinated codes") {
        val raw = """
            <think>let me look</think>
            ```json
            {"is_promotional": true, "is_subscription_confirmation": false, "deals": [
              {"kind":"coupon","title":"20% off for members","description":"Members only","code":"MEMBER20","percent_off":20,
               "amount_off":null,"currency":null,"link_id":"L1","expires_at":"2026-12-05T23:59","is_exclusive":true,
               "exclusivity_reason":"members only","confidence":0.9},
              {"kind":"coupon","title":"Made up","code":"FAKE99","is_exclusive":false,"confidence":0.4}
            ]}
            ```
            trailing words
        """.trimIndent()
        val r = LlmExtractor.parse(raw, prompt, input, content)
        r.isPromotional.shouldBeTrue()
        r.deals shouldHaveSize 2
        val real = r.deals[0]
        real.code shouldBe "MEMBER20"
        real.url shouldBe "https://shop.example/go"
        real.expiresAt shouldBe Instant.parse("2026-12-05T12:59:00Z")
        real.isExclusive.shouldBeTrue()
        r.deals[1].code.shouldBeNull()
    }

    test("non-JSON output is an error, empty deals are fine") {
        runCatching { LlmExtractor.parse("Sorry, I can't help", prompt, input, content) }.isFailure.shouldBeTrue()
        LlmExtractor.parse("""{"is_promotional": false, "deals": []}""", prompt, input, content).deals.shouldBeEmpty()
    }

    test("extractJson handles braces inside strings") {
        LlmExtractor.extractJson("""noise {"a": "x}y", "b": {"c": 1}} more""").shouldNotBeNull()["b"].shouldNotBeNull()
    }
})
