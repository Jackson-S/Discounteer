package com.discounteer.ozb

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import java.time.Instant

/** Mirrors the structure of https://www.ozbargain.com.au/deals/feed. */
val SAMPLE_FEED = """<?xml version="1.0" encoding="utf-8"?>
<rss version="2.0" xml:base="https://www.ozbargain.com.au" xmlns:atom="http://www.w3.org/2005/Atom" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:media="http://search.yahoo.com/mrss/" xmlns:ozb="https://www.ozbargain.com.au">
<channel>
 <title>OzBargain | New Deals, Coupons, Vouchers and Freebies</title>
 <link>https://www.ozbargain.com.au/deals/feed</link>
 <description></description>
 <language>en</language>
 <atom:link href="https://www.ozbargain.com.au/deals/feed" rel="self" type="application/rss+xml" />
 <item>
  <title>dreame L10s Ultra Gen2 Robot Vacuum and Mop $409.98 (RRP $1,699) Delivered @ Amazon AU</title>
  <link>https://www.ozbargain.com.au/node/986292</link>
  <description><![CDATA[<div style="float:right"><img src="https://files.ozbargain.com.au/n/92/986292l.jpg?h=b6083f42"/></div><p>Saw this on Amazon. Bought mine for $650 last month&hellip;</p>]]></description>
  <comments>https://www.ozbargain.com.au/node/986292#comment</comments>
  <category domain="https://www.ozbargain.com.au/cat/electrical-electronics">Electrical &amp; Electronics</category>
  <category domain="https://www.ozbargain.com.au/event/black-friday">Black Friday</category>
  <category domain="https://www.ozbargain.com.au/brand/dreame">Dreame</category>
  <category domain="https://www.ozbargain.com.au/product/dreame-l10s-ultra-gen2">Dreame L10s Ultra Gen2</category>
  <category domain="https://www.ozbargain.com.au/tag/robotic-vacuum-cleaner">Robotic Vacuum Cleaner</category>
  <ozb:meta comment-count="0" link="https://www.ozbargain.com.au/goto/986292" click-count="9" votes-pos="2" votes-neg="0" url="https://www.amazon.com.au/dp/B0DCFTXDVL" image="https://files.ozbargain.com.au/n/92/986292l.jpg?h=b6083f42" />
  <media:thumbnail url="https://files.ozbargain.com.au/n/92/986292l.jpg?h=b6083f42" />
  <pubDate>Sat, 28 Nov 2026 18:35:42 +1100</pubDate>
  <dc:creator>bms</dc:creator>
  <guid isPermaLink="false">986292 at https://www.ozbargain.com.au</guid>
 </item>
 <item>
  <title>Breville The Dual Boiler Coffee Machine - Stainless Steel $925 (Pay Less Button) + Delivery ($0 C&amp;C/in-Store) @ The Good Guys</title>
  <link>https://www.ozbargain.com.au/node/986291</link>
  <description><![CDATA[<p>Very cheap price on the popular Breville Dual Boiler.</p>]]></description>
  <category domain="https://www.ozbargain.com.au/cat/electrical-electronics">Electrical &amp; Electronics</category>
  <category domain="https://www.ozbargain.com.au/brand/breville">Breville</category>
  <category domain="https://www.ozbargain.com.au/product/breville-bes920">Breville BES920</category>
  <category domain="https://www.ozbargain.com.au/tag/coffee-machine">Coffee Machine</category>
  <ozb:meta comment-count="1" link="https://www.ozbargain.com.au/goto/986291" click-count="31" expiry="2026-12-01T00:00:00+11:00" votes-pos="3" votes-neg="1" url="https://www.thegoodguys.com.au/breville-the-dual-boiler-stainless-steel-bes920bss" image="https://files.ozbargain.com.au/n/91/986291l.jpg?h=733d2351" />
  <pubDate>Sat, 28 Nov 2026 18:29:27 +1100</pubDate>
  <dc:creator>shxhshzhz</dc:creator>
  <guid isPermaLink="false">986291 at https://www.ozbargain.com.au</guid>
 </item>
 <item>
  <title>Free Mystery Game @ Epic Games Store</title>
  <link>https://www.ozbargain.com.au/node/986200</link>
  <description><![CDATA[<p>Free game this week.</p>]]></description>
  <category domain="https://www.ozbargain.com.au/cat/gaming">Gaming</category>
  <ozb:meta comment-count="12" votes-pos="40" votes-neg="2" url="https://store.epicgames.com/en-US/free-games" />
  <pubDate>Sat, 28 Nov 2026 10:00:00 +1100</pubDate>
  <guid isPermaLink="false">986200 at https://www.ozbargain.com.au</guid>
 </item>
</channel>
</rss>"""

class OzbParserSpec : FunSpec({
    test("parses items with ozb:meta, categories, price and store") {
        val items = OzbParser.parse(SAMPLE_FEED)
        items shouldHaveSize 3
        val vac = items[0]
        vac.id shouldBe 986292
        vac.store shouldBe "Amazon AU"
        vac.price shouldBe "$409.98"
        vac.merchantHost shouldBe "amazon.com.au"
        vac.votesPos shouldBe 2
        vac.image shouldBe "https://files.ozbargain.com.au/n/92/986292l.jpg?h=b6083f42"
        vac.summary shouldBe "Saw this on Amazon. Bought mine for $650 last month…"
        vac.tags.map { it.kind }.toSet() shouldBe setOf("cat", "event", "brand", "product", "tag")
        vac.publishedAt shouldBe Instant.parse("2026-11-28T07:35:42Z")
        vac.author shouldBe "bms"

        val coffee = items[1]
        coffee.store shouldBe "The Good Guys"
        coffee.expiresAt shouldBe Instant.parse("2026-11-30T13:00:00Z")
        coffee.netVotes shouldBe 2
        items[2].price shouldBe "Free"
    }

    test("tolerates junk") {
        OzbParser.parse("<rss><channel><item><title>No link</title></item></channel></rss>") shouldHaveSize 0
    }
})

class OzbMatcherSpec : FunSpec({
    val items = OzbParser.parse(SAMPLE_FEED)
    val now = Instant.parse("2026-11-28T12:00:00Z")
    fun watch(keywords: String = "", sites: String = "", tags: String = "", exclude: String = "", minVotes: Int = 0) =
        OzbWatch(1, 1, "w", OzbWatch.terms(keywords), OzbWatch.terms(sites), OzbWatch.terms(tags), OzbWatch.terms(exclude), minVotes, true, true)
    fun hits(w: OzbWatch) = items.filter { OzbMatcher.matches(w, it, now) }.map { it.id }

    test("keywords match whole words in title, description and tags") {
        hits(watch(keywords = "robot vacuum")) shouldBe listOf(986292L)
        hits(watch(keywords = "coffee machine, game")) shouldBe listOf(986291L, 986200L)
        hits(watch(keywords = "vac")) shouldBe emptyList() // not a whole word
        hits(watch(keywords = "Robotic Vacuum Cleaner")) shouldBe listOf(986292L) // tag names count
    }

    test("websites match the merchant domain; other terms match the store name") {
        hits(watch(sites = "amazon.com.au")) shouldBe listOf(986292L)
        hits(watch(sites = "https://www.thegoodguys.com.au/")) shouldBe listOf(986291L)
        hits(watch(sites = "epicgames.com")) shouldBe listOf(986200L) // subdomain store.epicgames.com
        hits(watch(sites = "Good Guys")) shouldBe listOf(986291L)
        hits(watch(sites = "JB Hi-Fi")) shouldBe emptyList()
    }

    test("OzBargain brands/products/tags match by name or slug") {
        hits(watch(tags = "Breville")) shouldBe listOf(986291L)
        hits(watch(tags = "dreame-l10s-ultra-gen2")) shouldBe listOf(986292L)
        hits(watch(tags = "gaming")) shouldBe listOf(986200L)
    }

    test("groups combine with AND; exclusions and min votes veto") {
        hits(watch(keywords = "coffee", sites = "amazon.com.au")) shouldBe emptyList()
        hits(watch(sites = "amazon.com.au, thegoodguys.com.au", exclude = "breville")) shouldBe listOf(986292L)
        hits(watch(minVotes = 10)) shouldBe listOf(986200L)
        // Expired deals still match (deal history); expiry is filtered where matches are shown.
        items.filter { OzbMatcher.matches(watch(tags = "Breville"), it, Instant.parse("2026-12-02T00:00:00Z")) } shouldHaveSize 1
    }

    test("a disabled watch matches nothing; an empty watch matches everything") {
        hits(watch()).size shouldBe 3
        OzbMatcher.matches(watch().copy(enabled = false), items[0], now).shouldBeFalse()
        OzbMatcher.siteMatches("amazon.com", items[0]).shouldBeFalse()
        OzbMatcher.siteMatches("amazon", items[0]).shouldBeTrue() // store name "Amazon AU"
    }
})
