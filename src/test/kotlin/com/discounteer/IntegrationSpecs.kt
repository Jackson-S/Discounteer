package com.discounteer

import com.discounteer.extract.LlmConfig
import com.discounteer.mail.ParsedMail
import com.discounteer.repo.DealFilter
import com.discounteer.repo.RoundupSettings
import com.discounteer.repo.User
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetupTest
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import jakarta.mail.Flags
import jakarta.mail.Folder
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.Properties

private fun mail(id: String, subject: String, html: String, from: String = "deals@shop.example", at: Instant = Instant.now()) = ParsedMail(
    messageId = "<$id@shop.example>", fromAddress = from, fromName = "Shop Co", subject = subject, receivedAt = at,
    listId = "<news.shop.example>", listUnsubscribe = "<https://shop.example/unsub>", text = null, html = html, sizeBytes = html.length,
)

private const val WELCOME = """<p>Thanks for subscribing! Use code WELCOME15 for 15% off. Expires 31 December.</p>
<a href="https://shop.example/shop">Shop now</a><a href="https://shop.example/unsub">Unsubscribe</a><img src="https://shop.example/px.gif">"""

@EnabledIf(DatabaseAvailable::class)
class IngestSpec : FunSpec({
    lateinit var app: App
    lateinit var user: User
    beforeEach {
        app = TestDb.app(TestDb.fresh())
        user = TestDb.user(app)
    }

    test("ingesting a welcome email stores sender, deal and planned engagement") {
        val acct = TestDb.account(app, user)
        val out = app.ingest.ingest(acct, user, mail("1", "Welcome!", WELCOME), "INBOX", 10, inSpam = false)
        out.inserted.shouldBeTrue()
        val (deals, total) = app.deals.list(user.id, DealFilter())
        total shouldBe 1
        deals.single().code shouldBe "WELCOME15"
        deals.single().senderName shouldBe "Shop Co"
        val tasks = app.engagement.forEmail(out.emailId!!)
        tasks.map { it.kind } shouldContain "open"
        tasks.mapNotNull { it.url } shouldNotContain "https://shop.example/unsub"
        app.senders.listWithStats(user.id).single().let { it.sender.emailCount shouldBe 1; it.dealCount shouldBe 1 }
    }

    test("the same message seen again (moved folders) is relocated, not duplicated") {
        val acct = TestDb.account(app, user)
        app.ingest.ingest(acct, user, mail("1", "Welcome!", WELCOME), "Junk", 3, inSpam = true)
        val again = app.ingest.ingest(acct, user, mail("1", "Welcome!", WELCOME), "INBOX", 44, inSpam = false)
        again.inserted.shouldBeFalse()
        app.emails.list(user.id, null, null, false, 10, 0).first.single().email.let { it.folder shouldBe "INBOX"; it.uid shouldBe 44L; it.inSpam.shouldBeFalse() }
        app.deals.list(user.id, DealFilter()).second shouldBe 1
    }

    test("muted senders and disabled engagement are respected") {
        val acct = TestDb.account(app, user)
        val first = app.ingest.ingest(acct, user, mail("1", "Welcome!", WELCOME), "INBOX", 1, false)
        val sender = app.senders.listWithStats(user.id).single().sender
        app.senders.update(sender.id, user.id, engagementEnabled = false, muted = true)
        app.engagement.skipPendingForSender(user.id, sender.id)
        app.engagement.forEmail(first.emailId!!).all { it.status == "skipped" }.shouldBeTrue()
        val second = app.ingest.ingest(acct, user, mail("2", "Another", WELCOME.replace("WELCOME15", "AGAIN20")), "INBOX", 2, false)
        app.engagement.forEmail(second.emailId!!).shouldBeEmpty()
        app.deals.list(user.id, DealFilter()).second shouldBe 0 // muted senders are hidden
    }

    test("deal status changes and filters") {
        val acct = TestDb.account(app, user)
        app.ingest.ingest(acct, user, mail("1", "Welcome!", WELCOME), "INBOX", 1, false)
        app.ingest.ingest(acct, user, mail("2", "Big sale", "<p>Sitewide sale: 30% off everything, no code needed.</p>"), "INBOX", 2, false)
        app.deals.list(user.id, DealFilter(exclusive = true)).second shouldBe 1
        app.deals.list(user.id, DealFilter(exclusive = null)).second shouldBe 2
        app.deals.list(user.id, DealFilter(exclusive = null, q = "welcome")).second shouldBe 1
        val id = app.deals.list(user.id, DealFilter()).first.single().id
        app.deals.setStatus(id, user.id, "used")
        app.deals.list(user.id, DealFilter()).second shouldBe 0
        app.deals.list(user.id, DealFilter(status = "used")).second shouldBe 1
        app.deals.stats(user.id).used shouldBe 1
    }

    test("LLM results replace untouched heuristic deals but keep ones the user acted on") {
        val acct = TestDb.account(app, user)
        val out = app.ingest.ingest(acct, user, mail("1", "Two offers", "<p>Use code KEEPME1 for 10% off. Use code DROPME2 for 5% off.</p>"), "INBOX", 1, false)
        val deals = app.deals.forEmail(out.emailId!!)
        app.deals.setStatus(deals.first { it.code == "KEEPME1" }.id, user.id, "used")
        val email = app.emails.byId(out.emailId!!)!!
        val llmDeal = com.discounteer.extract.DealCandidate(
            com.discounteer.extract.DealKind.COUPON, "10% off for subscribers", "", "KEEPME1", 10.0, null, null, null, null, true, 75, "llm", 0.9,
        )
        val newDeal = llmDeal.copy(code = null, kind = com.discounteer.extract.DealKind.FREE_SHIPPING, title = "Free shipping")
        app.dealService.applyLlm(email, com.discounteer.extract.LlmResult(true, false, listOf(llmDeal, newDeal)))
        val after = app.deals.forEmail(out.emailId!!)
        after.map { it.code } shouldBe listOf("KEEPME1", null)
        after.first().status shouldBe "used"
        after.first().source shouldBe "llm"
        app.emails.byId(out.emailId!!)!!.llmAt.shouldNotBeNull()
    }

    test("pruning removes bodies older than the retention window but keeps deals") {
        val acct = TestDb.account(app, user)
        val old = Instant.now().minus(Duration.ofDays(200))
        val out = app.ingest.ingest(acct, user, mail("1", "Old", WELCOME, at = old), "INBOX", 1, false)
        app.emails.pruneBodies() shouldBe 1
        app.emails.byId(out.emailId!!)!!.htmlBody shouldBe null
        app.deals.forEmail(out.emailId!!) shouldHaveSize 1
    }
})

@EnabledIf(DatabaseAvailable::class)
class ImapPollerSpec : FunSpec({
    val green = GreenMail(ServerSetupTest.SMTP_IMAP.map { it.dynamicPort() }.toTypedArray())
    fun imapPort() = green.imap.port
    fun smtpPort() = green.smtp.port
    beforeSpec { green.start() }
    afterSpec { green.stop() }
    lateinit var app: App
    lateinit var user: User
    beforeEach {
        green.purgeEmailFromAllMailboxes()
        app = TestDb.app(TestDb.fresh())
        user = TestDb.user(app)
    }

    fun message(id: String, subject: String, html: String): MimeMessage = MimeMessage(Session.getInstance(Properties())).apply {
        setFrom(InternetAddress("deals@shop.example", "Shop Co"))
        setRecipients(Message.RecipientType.TO, "burner@test.local")
        setSubject(subject)
        setHeader("List-Unsubscribe", "<https://shop.example/unsub>")
        setContent(html, "text/html; charset=utf-8")
        sentDate = Date()
        saveChanges()
        setHeader("Message-ID", "<$id@shop.example>")
    }

    test("polls the inbox, rescues wanted mail from Junk and later marks opened mail as read") {
        val gm = green.setUser("burner@test.local", "burner@test.local", "pw")
        gm.deliver(message("a", "Welcome", WELCOME))
        val junk = green.managers.imapHostManager.createMailbox(gm, "Junk")
        junk.appendMessage(message("b", "VIP early access", "<p>Subscribers only: early access, 25% off with code VIP25.</p><a href='https://shop.example/vip'>Shop now</a>"), Flags(), Date())

        val acct = TestDb.account(app, user, imapPort(), smtpPort())
        val r = app.poller.poll(acct)
        r.newEmails shouldBe 2
        r.rescued shouldBe 1
        r.newDeals shouldBeGreaterThan 1

        // Junk is empty, both messages are in the inbox now.
        val store = com.discounteer.mail.Imap.connect(com.discounteer.mail.ImapSettings("127.0.0.1", imapPort(), com.discounteer.repo.Security.NONE, "burner@test.local", "pw"))
        store.getFolder("Junk").apply { open(Folder.READ_ONLY) }.messageCount shouldBe 0
        val inbox = store.getFolder("INBOX").apply { open(Folder.READ_ONLY) }
        inbox.messageCount shouldBe 2
        inbox.messages.none { it.isSet(Flags.Flag.SEEN) }.shouldBeTrue() // fetching never marks read
        store.close()

        val emails = app.emails.list(user.id, null, null, false, 10, 0).first
        emails.first { it.email.subject == "VIP early access" }.email.rescuedFromSpam.shouldBeTrue()

        // Second poll: nothing new; relocates the rescued message to its inbox UID. Then mark everything as opened.
        app.poller.poll(acct).newEmails shouldBe 0
        emails.forEach { app.emails.requestMarkRead(it.email.id) }
        app.poller.poll(acct).markedRead shouldBe 2
        val store2 = com.discounteer.mail.Imap.connect(com.discounteer.mail.ImapSettings("127.0.0.1", imapPort(), com.discounteer.repo.Security.NONE, "burner@test.local", "pw"))
        store2.getFolder("INBOX").apply { open(Folder.READ_ONLY) }.messages.all { it.isSet(Flags.Flag.SEEN) }.shouldBeTrue()
        store2.close()
    }

    test("incremental polling picks up only new messages") {
        val gm = green.setUser("burner@test.local", "burner@test.local", "pw")
        gm.deliver(message("a", "One", WELCOME))
        val acct = TestDb.account(app, user, imapPort(), smtpPort())
        app.poller.poll(acct).newEmails shouldBe 1
        gm.deliver(message("b", "Two", WELCOME.replace("WELCOME15", "SECOND20")))
        app.poller.poll(acct).let { it.newEmails shouldBe 1; it.fetched shouldBe 1 }
        app.poller.poll(acct).fetched shouldBe 0
    }

    test("bad credentials are recorded on the account") {
        green.setUser("burner@test.local", "burner@test.local", "pw")
        val acct = TestDb.account(app, user, imapPort(), smtpPort(), password = "wrong")
        runCatching { app.poller.poll(acct) }.isFailure.shouldBeTrue()
        app.accounts.byId(acct.id)!!.lastError.shouldNotBeNull()
    }

    test("round-ups are sent through the user's own SMTP and deals are marked as sent") {
        green.setUser("burner@test.local", "burner@test.local", "pw")
        val acct = TestDb.account(app, user, imapPort(), smtpPort())
        app.ingest.ingest(acct, user, mail("1", "Welcome!", WELCOME), "INBOX", 1, false)
        val s = RoundupSettings(user.id, enabled = true, toAddress = "primary@test.local", sendAccountId = acct.id)
        app.roundups.save(s)
        app.roundup.sendNow(user, s) shouldStartWith "Sent 1 deal"
        green.waitForIncomingEmail(5000, 1).shouldBeTrue()
        val received = green.receivedMessages.single { it.allRecipients.any { r -> r.toString() == "primary@test.local" } }
        received.subject shouldContain "1 new deal"
        com.icegreen.greenmail.util.GreenMailUtil.getBody(received) shouldContain "WELCOME15"
        app.deals.forRoundup(user.id, true, 0.0).shouldBeEmpty()
        // A scheduled run with nothing new is skipped and rescheduled.
        app.roundup.sendNow(user, s, scheduled = true) shouldBe "Nothing new to send"
        app.roundups.get(user.id).nextRunAt.shouldNotBeNull()
    }
})

@EnabledIf(DatabaseAvailable::class)
class EngagementWorkerSpec : FunSpec({

    test("opens load images, clicks follow redirects, unsafe redirect targets are never requested") {
        FakeHttp(
            mapOf(
                "/px.gif" to { _ -> Triple(200, mapOf("Content-Type" to "image/gif"), "GIF89a") },
                "/hero.png" to { _ -> Triple(200, emptyMap(), "png") },
                "/c/shop" to { _ -> Triple(302, mapOf("Location" to "/landing"), "") },
                "/landing" to { _ -> Triple(200, emptyMap(), "<html>hi</html>") },
                "/c/sneaky" to { _ -> Triple(302, mapOf("Location" to "/unsubscribe?u=1"), "") },
            ),
        ).use { http ->
            val app = TestDb.app(TestDb.fresh())
            val user = TestDb.user(app)
            val acct = TestDb.account(app, user)
            val html = """<img src="${http.base}/px.gif"><img src="${http.base}/hero.png"><a href="${http.base}/c/shop">Shop now</a>"""
            val out = app.ingest.ingest(acct, user, mail("1", "Sale", "<p>20% off with code ABCD12</p>$html"), "INBOX", 1, false)
            val emailId = out.emailId!!
            // Make everything due now and add a sneaky click.
            app.db.update("UPDATE engagement_tasks SET scheduled_at = now() - interval '1 minute' WHERE email_id = ?", emailId)
            app.db.tx { app.engagement.schedule(this, user.id, emailId, "click", "${http.base}/c/sneaky", Instant.now().minusSeconds(5)) }
            app.engagement.forEmail(emailId).none { it.kind == "click" && it.url == "${http.base}/c/shop" }.let { noShop ->
                if (noShop) app.db.tx { app.engagement.schedule(this, user.id, emailId, "click", "${http.base}/c/shop", Instant.now().minusSeconds(5)) }
            }

            app.engagementWorker.runDue(20) shouldBeGreaterThan 1
            val hits = http.hits.toList()
            hits shouldContain "/px.gif"
            hits shouldContain "/hero.png"
            hits shouldContain "/landing"
            hits.none { it.startsWith("/unsubscribe") }.shouldBeTrue()
            val tasks = app.engagement.forEmail(emailId)
            tasks.first { it.kind == "open" }.status shouldBe "done"
            tasks.first { it.url?.endsWith("/c/sneaky") == true }.let { it.status shouldBe "skipped"; it.result!! shouldContain "unsubscribe" }
            app.emails.pendingMarkRead(acct.id).map { it.id } shouldContain emailId
        }
    }

    test("private addresses are blocked unless allowed") {
        val app = TestDb.app(TestDb.fresh(), TestDb.config { copy(allowPrivateNetworkFetch = false) })
        app.fetcher.get("http://127.0.0.1:9/x", image = false).note shouldStartWith "blocked"
    }
})

@EnabledIf(DatabaseAvailable::class)
class LlmServiceSpec : FunSpec({

    test("backfills emails only while the LLM endpoint is reachable") {
        val app = TestDb.app(TestDb.fresh())
        val user = TestDb.user(app)
        val acct = TestDb.account(app, user)
        app.ingest.ingest(acct, user, mail("1", "Members get more", "<p>Members only: 20% off with code MEMBER20.</p><a href='https://shop.example/go'>Shop now</a>"), "INBOX", 1, false)
        app.ingest.ingest(acct, user, mail("2", "Newsletter", "<p>Read our stories.</p>"), "INBOX", 2, false)

        // Configured but nothing is listening: nothing processed, nothing penalised.
        app.settings.saveLlm(LlmConfig(true, "http://127.0.0.1:9/v1", "test-model"), null)
        app.llm.runBatch() shouldBe 0
        app.llm.status().let { it.available.shouldBeFalse(); it.pending shouldBe 2 }

        val reply = """{"choices":[{"message":{"role":"assistant","content":"{\"is_promotional\":true,\"deals\":[{\"kind\":\"coupon\",\"title\":\"20% off for members\",\"code\":\"MEMBER20\",\"percent_off\":20,\"link_id\":\"L1\",\"is_exclusive\":true,\"exclusivity_reason\":\"members only\",\"confidence\":0.93}]}"}}]}"""
        FakeHttp(
            mapOf(
                "/v1/models" to { _ -> Triple(200, mapOf("Content-Type" to "application/json"), """{"data":[{"id":"test-model"}]}""") },
                "/v1/chat/completions" to { ex ->
                    val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
                    if (body.contains("Members only")) Triple(200, emptyMap(), reply)
                    else Triple(200, emptyMap(), """{"choices":[{"message":{"content":"{\"is_promotional\":false,\"deals\":[]}"}}]}""")
                },
            ),
        ).use { http ->
            app.settings.saveLlm(LlmConfig(true, "${http.base}/v1", "test-model"), "secret-key")
            app.llm.runBatch() shouldBe 2
            app.llm.status().let { it.available.shouldBeTrue(); it.pending shouldBe 0 }
            val deal = app.deals.list(user.id, DealFilter()).first.single()
            deal.source shouldBe "llm"
            deal.title shouldBe "20% off for members"
            deal.url shouldBe "https://shop.example/go"
            app.settings.llm().apiKey shouldBe "secret-key"
        }
    }
})
