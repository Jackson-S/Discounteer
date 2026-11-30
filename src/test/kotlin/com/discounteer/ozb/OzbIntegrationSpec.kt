package com.discounteer.ozb

import com.discounteer.DatabaseAvailable
import com.discounteer.FakeHttp
import com.discounteer.TestDb
import com.discounteer.repo.RoundupSettings
import com.discounteer.web.discounteer
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.concurrent.atomic.AtomicReference

/** Serves the sample feed with an ETag and honours If-None-Match. */
private class FakeOzb : AutoCloseable {
    val body = AtomicReference(SAMPLE_FEED.replace("2026-12-01T00:00:00+11:00", "2099-12-01T00:00:00+11:00"))
    var userAgents = mutableListOf<String>()
    var notModified = 0
    val http = FakeHttp(
        mapOf(
            "/deals/feed" to { ex ->
                userAgents += ex.requestHeaders.getFirst("User-Agent") ?: ""
                val etag = "\"" + body.get().hashCode() + "\""
                if (ex.requestHeaders.getFirst("If-None-Match") == etag) {
                    notModified++
                    Triple(304, emptyMap(), "")
                } else {
                    Triple(200, mapOf("ETag" to etag, "Content-Type" to "application/rss+xml"), body.get())
                }
            },
        ),
    )
    val url get() = "${http.base}/deals/feed"
    override fun close() = http.close()
}

@EnabledIf(DatabaseAvailable::class)
class OzbIntegrationSpec : FunSpec({

    test("fetches only when someone watches, matches new items, uses conditional requests, and re-matches on edit") {
        FakeOzb().use { feed ->
            val app = TestDb.app(TestDb.fresh())
            val user = TestDb.user(app)
            app.settingsRepo.set("ozb_feeds", feed.url) // tests bypass the https/ozbargain.com.au check

            app.ozb.refreshIfDue() shouldBe 0
            feed.userAgents.size shouldBe 0 // nobody is watching: no requests

            val coffee = app.ozbRepo.createWatch(user.id, OzbRepo.WatchInput("Coffee", "coffee machine", "", "", "", 0, true, true))
            val amazon = app.ozbRepo.createWatch(user.id, OzbRepo.WatchInput("Amazon, popular", "", "amazon.com.au", "", "", 5, true, true))
            app.ozb.refresh() shouldBe 1 // coffee matches; the Amazon deal has only 2 votes
            feed.userAgents.first() shouldContain "Discounteer"
            app.ozbRepo.itemCount() shouldBe 3

            // Same feed again: 304, nothing new.
            app.ozb.refresh() shouldBe 0
            feed.notModified shouldBe 1

            // Votes climb past the watch's minimum: the Amazon deal now matches.
            feed.body.set(feed.body.get().replace("""votes-pos="2" votes-neg="0" url="https://www.amazon.com.au""", """votes-pos="9" votes-neg="0" url="https://www.amazon.com.au"""))
            app.ozb.refresh() shouldBe 1
            app.ozbRepo.matches(user.id, amazon, "active", false, 10, 0).first.single().item.netVotes shouldBe 9

            // Editing a watch re-applies it to recent items and drops matches that no longer fit.
            val edited = OzbRepo.WatchInput("Coffee", "vacuum", "", "", "", 0, true, true)
            app.ozbRepo.updateWatch(coffee, user.id, edited)
            app.ozb.rematch(app.ozbRepo.watch(coffee, user.id)!!) shouldBe 1
            app.ozbRepo.matches(user.id, coffee, "active", false, 10, 0).first.map { it.item.id } shouldBe listOf(986292L)

            // Round-up: one section entry per item even when two watches matched it, then marked sent.
            val s = RoundupSettings(user.id, enabled = true, toAddress = "me@x.test")
            val preview = app.roundup.preview(user, s).first
            preview.html shouldContain "OzBargain matches"
            preview.html shouldContain "https://www.ozbargain.com.au/node/986292"
            app.ozbRepo.forRoundup(user.id).map { it.item.id } shouldBe listOf(986292L)
            app.ozbRepo.markRoundupSent(user.id, listOf(986292L))
            app.ozbRepo.forRoundup(user.id) shouldBe emptyList()
        }
    }

    test("feed URL settings only accept OzBargain over HTTPS") {
        OzbService.validFeed("https://www.ozbargain.com.au/deals/feed") shouldBe true
        OzbService.validFeed("https://www.ozbargain.com.au/cat/computing/feed") shouldBe true
        OzbService.validFeed("http://www.ozbargain.com.au/deals/feed").shouldBeFalse()
        OzbService.validFeed("https://evil.example/ozbargain.com.au").shouldBeFalse()
        OzbService.validFeed("https://ozbargain.com.au.evil.example/feed").shouldBeFalse()
    }

    test("API: create (validated), preview, list, dismiss and delete watches and matches") {
        FakeOzb().use { feed ->
            val app = TestDb.app(TestDb.fresh())
            TestDb.user(app, email = "me@x.test")
            app.settingsRepo.set("ozb_feeds", feed.url)
            testApplication {
                application { discounteer(app) }
                val c = createClient { install(HttpCookies) }
                suspend fun send(method: String, path: String, body: String? = null) = when (method) {
                    "POST" -> c.post(path) { header("X-Discounteer", "1"); if (body != null) { contentType(ContentType.Application.Json); setBody(body) } }
                    "PUT" -> c.put(path) { header("X-Discounteer", "1"); contentType(ContentType.Application.Json); setBody(body!!) }
                    "PATCH" -> c.patch(path) { header("X-Discounteer", "1"); contentType(ContentType.Application.Json); setBody(body!!) }
                    "DELETE" -> c.delete(path) { header("X-Discounteer", "1") }
                    else -> c.get(path)
                }
                send("POST", "/api/auth/login", """{"email":"me@x.test","password":"password-123"}""").status shouldBe HttpStatusCode.OK

                send("POST", "/api/ozb/refresh").bodyAsText() shouldContain "\"items\":3"
                send("POST", "/api/ozb/watches", """{"name":"Nothing"}""").status shouldBe HttpStatusCode.BadRequest
                send("POST", "/api/ozb/preview", """{"name":"p","sites":"thegoodguys.com.au"}""").bodyAsText() shouldContain "Breville"

                val created = send("POST", "/api/ozb/watches", """{"name":"Good Guys","sites":"Good Guys\nthegoodguys.com.au"}""").bodyAsText()
                created shouldContain "\"activeMatches\":1"
                val id = created.substringAfter("\"id\":").substringBefore(",")

                val matches = send("GET", "/api/ozb/matches").bodyAsText()
                matches shouldContain "\"store\":\"The Good Guys\""
                matches shouldContain "\"price\":\"\$925\""
                send("PATCH", "/api/ozb/matches/$id/986291", """{"status":"dismissed"}""").status shouldBe HttpStatusCode.OK
                send("GET", "/api/ozb/matches").bodyAsText() shouldContain "\"total\":0"
                send("GET", "/api/ozb/matches?status=dismissed").bodyAsText() shouldContain "\"total\":1"

                send("PUT", "/api/ozb/watches/$id", """{"name":"Good Guys coffee","sites":"thegoodguys.com.au","keywords":"coffee"}""").status shouldBe HttpStatusCode.OK
                send("GET", "/api/ozb/watches").bodyAsText() shouldContain "Good Guys coffee"
                send("DELETE", "/api/ozb/watches/$id").status shouldBe HttpStatusCode.OK
                send("GET", "/api/ozb/watches").bodyAsText() shouldBe "[]"

                // Admin feed settings reject non-OzBargain URLs.
                send("PUT", "/api/admin/settings", """{"registrationOpen":false,"llm":{"enabled":false,"baseUrl":"","model":""},"ozbargain":{"feeds":["https://evil.example/feed"],"intervalMinutes":10}}""")
                    .status shouldBe HttpStatusCode.BadRequest
                send("GET", "/api/admin/settings").bodyAsText() shouldContain "\"intervalMinutes\":10"
                feed.userAgents shouldContain feed.userAgents.first()
            }
        }
    }
})

private fun historyFeed(id: Long, title: String, daysAgo: Long, expired: Boolean): String {
    val pub = java.time.ZonedDateTime.now(java.time.ZoneId.of("Australia/Sydney")).minusDays(daysAgo).format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
    val exp = if (expired) """ expiry="${java.time.OffsetDateTime.now().minusDays(daysAgo - 2)}"""" else ""
    return """<?xml version="1.0"?><rss version="2.0" xmlns:ozb="https://www.ozbargain.com.au" xmlns:dc="http://purl.org/dc/elements/1.1/"><channel>
      <item><title>$title @ The Good Guys</title><link>https://www.ozbargain.com.au/node/$id</link><description>old one</description>
      <category domain="https://www.ozbargain.com.au/brand/breville">Breville</category>
      <ozb:meta votes-pos="12" votes-neg="0"$exp url="https://www.thegoodguys.com.au/x" /><pubDate>$pub</pubDate></item>
    </channel></rss>"""
}

@EnabledIf(DatabaseAvailable::class)
class OzbHistorySpec : FunSpec({
    test("finds past deals through OzBargain's own brand/product/tag feeds, politely, and keeps them as history") {
        val requested = java.util.concurrent.ConcurrentLinkedQueue<String>()
        FakeHttp(
            mapOf(
                "/brand/breville/feed" to { ex -> requested += ex.requestURI.path; Triple(200, emptyMap(), historyFeed(900001, "Breville Barista Express \$499", 20, expired = true)) },
                "/product/breville/feed" to { ex -> requested += ex.requestURI.path; Triple(404, emptyMap(), "") },
                "/product/kindle-paperwhite/feed" to { ex -> requested += ex.requestURI.path; Triple(404, emptyMap(), "") },
                "/brand/kindle-paperwhite/feed" to { ex -> requested += ex.requestURI.path; Triple(404, emptyMap(), "") },
                "/tag/kindle-paperwhite/feed" to { ex -> requested += ex.requestURI.path; Triple(404, emptyMap(), "") },
                "/cat/kindle-paperwhite/feed" to { ex -> requested += ex.requestURI.path; Triple(404, emptyMap(), "") },
            ),
        ).use { site ->
            val app = TestDb.app(TestDb.fresh())
            val user = TestDb.user(app)
            val svc = OzbService(app.settingsRepo, app.ozbRepo, baseUrl = site.base, historyDelayMillis = 0)
            val id = app.ozbRepo.createWatch(user.id, OzbRepo.WatchInput("Coffee", "", "", "Breville\nKindle Paperwhite", "", 0, true, true))
            val watch = app.ozbRepo.watch(id, user.id)!!

            val r = svc.history(watch)
            r.feeds shouldBe listOf("/brand/breville/feed")
            r.unresolved shouldBe listOf("Kindle Paperwhite")
            r.itemsFound shouldBe 1
            r.newMatches shouldBe 1
            requested.toList() shouldBe listOf(
                "/product/breville/feed", "/brand/breville/feed",
                "/product/kindle-paperwhite/feed", "/brand/kindle-paperwhite/feed", "/tag/kindle-paperwhite/feed", "/cat/kindle-paperwhite/feed",
            )

            // Expired history is kept but hidden by default.
            app.ozbRepo.matches(user.id, id, "active", includeExpired = false, 10, 0).second shouldBe 0
            app.ozbRepo.matches(user.id, id, "active", includeExpired = true, 10, 0).first.single().item.title shouldContain "Barista Express"
            app.ozbRepo.forRoundup(user.id) shouldBe emptyList()

            // Now that Breville is a known brand, and the feed was fetched recently, a second look makes no request for it.
            requested.clear()
            svc.history(watch).feeds shouldContain "/brand/breville/feed"
            requested.toList().none { it.contains("breville") } shouldBe true
        }
    }

    test("'keep collecting' fetches even when nobody has a watch") {
        FakeOzb().use { feed ->
            val app = TestDb.app(TestDb.fresh())
            app.settingsRepo.set("ozb_feeds", feed.url)
            app.ozb.refreshIfDue() shouldBe 0
            feed.userAgents.size shouldBe 0
            app.ozb.saveOptions(alwaysCollect = true, retentionDays = 120)
            app.ozb.refreshIfDue()
            feed.userAgents.size shouldBe 1
            app.ozbRepo.itemCount() shouldBe 3
            app.ozb.retentionDays() shouldBe 120
        }
    }
})
