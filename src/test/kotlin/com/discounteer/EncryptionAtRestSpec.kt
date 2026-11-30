package com.discounteer

import com.discounteer.mail.ParsedMail
import com.discounteer.repo.EmailRepo
import com.discounteer.security.EmailCipher
import com.discounteer.security.EmailCipher.Content
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import java.time.Instant

class EmailCipherSpec : FunSpec({
    val cipher = EmailCipher("test-secret-0123456789")

    test("round-trips any combination of fields") {
        checkAll(100, Arb.string(0..500).orNull(), Arb.string(0..2000).orNull(), Arb.string(0..100).orNull()) { t, h, u ->
            val c = Content(t, h, u)
            val box = cipher.seal(7, c)
            if (c.isEmpty) box.shouldBeNull() else cipher.open(7, box!!) shouldBe c
        }
    }

    test("is bound to the owning user, the key, and the exact bytes") {
        val box = cipher.seal(7, Content("hi", "<p>WELCOME15</p>", null))!!
        shouldThrowAny { cipher.open(8, box) }
        shouldThrowAny { EmailCipher("another-secret-012345").open(7, box) }
        shouldThrowAny { cipher.open(7, box.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }) }
    }

    test("compresses before encrypting") {
        val html = "<table><tr><td>Use code WELCOME15 for 15% off</td></tr></table>".repeat(400)
        cipher.seal(1, Content(null, html, null))!!.size shouldBeLessThan html.length / 10
    }
})

@EnabledIf(DatabaseAvailable::class)
class EncryptionAtRestSpec : FunSpec({
    val html = "<p>Thanks for subscribing! Use code WELCOME15 for 15% off.</p>"

    test("email content is never stored in plaintext, but reads back normally") {
        val app = TestDb.app(TestDb.fresh())
        val user = TestDb.user(app)
        val acct = TestDb.account(app, user)
        val out = app.ingest.ingest(
            acct, user,
            ParsedMail("<1@s>", "deals@shop.example", "Shop", "Welcome", Instant.now(), "<list>", "<https://shop.example/unsub?token=SECRET-TOKEN>", "plain WELCOME15", html, 100),
            "INBOX", 1, false,
        )
        val id = out.emailId!!

        // Raw row: plaintext columns empty, ciphertext contains none of the content.
        val raw = app.db.one("SELECT html_body, text_body, list_unsubscribe, content_enc FROM emails WHERE id = ?", id) {
            listOf(it.strOrNull("html_body"), it.strOrNull("text_body"), it.strOrNull("list_unsubscribe")) to it.bytes("content_enc")
        }!!
        raw.first shouldBe listOf(null, null, null)
        val bytes = raw.second.shouldNotBeNull()
        String(bytes, Charsets.ISO_8859_1).let { it.contains("WELCOME15").shouldBeFalse(); it.contains("SECRET-TOKEN").shouldBeFalse() }

        // Reads, extraction and engagement still see the content.
        app.emails.byId(id)!!.let {
            it.htmlBody shouldBe html
            it.textBody shouldBe "plain WELCOME15"
            it.listUnsubscribe!! shouldContain "SECRET-TOKEN"
        }
        app.deals.forEmail(id).single().code shouldBe "WELCOME15"
        app.emails.list(user.id, "Welcome", null, false, 10, 0).second shouldBe 1 // metadata search still works

        // A different APP_SECRET can't read it (and doesn't crash).
        EmailRepo(app.db, EmailCipher("some-other-secret-xyz")).byId(id)!!.htmlBody.shouldBeNull()
    }

    test("rows stored before encryption are converted on start, and pruning clears the ciphertext") {
        val app = TestDb.app(TestDb.fresh())
        val user = TestDb.user(app)
        val acct = TestDb.account(app, user)
        val legacyId = app.db.insert(
            """INSERT INTO emails (user_id, account_id, message_id, folder, uid, subject, received_at, html_body, text_body, list_unsubscribe)
               VALUES (?, ?, '<old@s>', 'INBOX', 1, 'Old one', now() - interval '400 days', ?, 'old text', '<https://u>') RETURNING id""",
            user.id, acct.id, html,
        )
        app.emails.byId(legacyId)!!.htmlBody shouldBe html // legacy rows readable before conversion

        app.emails.encryptLegacyContent() shouldBe 1
        app.emails.encryptLegacyContent() shouldBe 0
        app.db.one("SELECT html_body IS NULL AND text_body IS NULL AND list_unsubscribe IS NULL AND content_enc IS NOT NULL AS ok FROM emails WHERE id = ?", legacyId) { it.bool("ok") } shouldBe true
        app.emails.byId(legacyId)!!.let { it.htmlBody shouldBe html; it.textBody shouldBe "old text"; it.listUnsubscribe shouldBe "<https://u>" }

        app.emails.pruneBodies() shouldBe 1 // 400 days old, default retention 90
        app.db.one("SELECT content_enc IS NULL AS gone FROM emails WHERE id = ?", legacyId) { it.bool("gone") } shouldBe true
    }
})
