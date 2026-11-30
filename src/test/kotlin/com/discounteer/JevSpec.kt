package com.discounteer

import com.discounteer.extract.JevClient
import com.discounteer.extract.JevConfig
import com.discounteer.mail.ParsedMail
import com.discounteer.repo.DealFilter
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue

/** Speaks jev's wire format: POST /v1/systemone {model, state, questions{key:{type:"noul",instructions}}} -> {answers{key:{noul:p}}}. */
private class FakeJev(var failWith: Int? = null) : AutoCloseable {
    val requests = ConcurrentLinkedQueue<kotlinx.serialization.json.JsonObject>()
    val auth = ConcurrentLinkedQueue<String>()
    val http = FakeHttp(
        mapOf(
            "/health" to { _ -> Triple(200, emptyMap(), """{"status":"ok"}""") },
            "/v1/systemone" to { ex ->
                ex.requestHeaders.getFirst("Authorization")?.let { auth += it }
                val req = Json.parseToJsonElement(ex.requestBody.readBytes().toString(Charsets.UTF_8)).jsonObject
                requests += req
                val fail = failWith
                if (fail != null) {
                    Triple(fail, emptyMap(), "boom")
                } else {
                    val state = req["state"]!!.jsonPrimitive.content
                    val members = state.contains("Members only")
                    val answers = req["questions"]!!.jsonObject.keys.joinToString(",") { k ->
                        val p = when {
                            k.endsWith("_x") -> if (members) 0.93 else 0.08
                            else -> if (members) 0.97 else 0.2
                        }
                        """"$k":{"type":"noul","noul":$p}"""
                    }
                    Triple(200, mapOf("Content-Type" to "application/json"), """{"model":"jevos-v5","answers":{$answers},"usage":{"input_tokens":40,"output_tokens":0}}""")
                }
            },
        ),
    )
    override fun close() = http.close()
}

private fun mail(id: String, subject: String, html: String) = ParsedMail(
    "<$id@shop.example>", "deals@shop.example", "Shop", subject, Instant.now(), "<list>", "<https://shop.example/u>", null, html, html.length,
)

class JevClientSpec : FunSpec({
    test("questions are keyed per deal and mention the code") {
        val q = JevClient.questionsFor(42, "20% off", "SAVE20")
        q.keys shouldBe setOf("42_x", "42_r")
        q["42_x"]!! shouldContain "(code SAVE20)"
    }
})

@EnabledIf(DatabaseAvailable::class)
class JevSpec : FunSpec({

    test("judges new deals, sends the wire format and API key, and re-checks deals the LLM rewrites") {
        FakeJev().use { jev ->
            val app = TestDb.app(TestDb.fresh())
            val user = TestDb.user(app)
            val acct = TestDb.account(app, user)
            // The rules engine thinks the first is exclusive-ish and the second public; jev decides.
            app.ingest.ingest(acct, user, mail("1", "Members only offer", "<p>Members only: use code MEMBER20 for 20% off.</p>"), "INBOX", 1, false)
            app.ingest.ingest(acct, user, mail("2", "Exclusive savings", "<p>Exclusive savings: 30% off sitewide with code BIGSALE30.</p>"), "INBOX", 2, false)

            app.jev.runBatch() shouldBe 0 // disabled by default
            app.settings.saveJev(JevConfig(enabled = true, baseUrl = jev.http.base, apiKey = "k-123"), "k-123")
            app.jev.runBatch() shouldBe 2
            app.jev.runBatch() shouldBe 0 // nothing left
            app.jev.status().let { it.available.shouldBeTrue(); it.pending shouldBe 0 }

            val req = jev.requests.first()
            req["model"]!!.jsonPrimitive.content shouldBe "jev-latest"
            req["state"]!!.jsonPrimitive.content shouldStartWith "From: Shop <deals@shop.example>"
            req["questions"]!!.jsonObject.values.first().jsonObject["type"]!!.jsonPrimitive.content shouldBe "noul"
            jev.auth shouldContainAll listOf("Bearer k-123")

            val deals = app.deals.list(user.id, DealFilter(exclusive = null)).first.associateBy { it.code }
            deals["MEMBER20"]!!.let {
                it.isExclusive.shouldBeTrue()
                it.exclusivityScore shouldBe 93
                it.exclusivityReason shouldStartWith "jev: 93% likely subscriber-only"
                it.jevExclusive.shouldNotBeNull()
            }
            deals["BIGSALE30"]!!.let {
                it.isExclusive.shouldBeFalse()
                it.exclusivityScore shouldBe 8
                it.confidence shouldBeLessThan 0.6 // low P(redeemable) lowers confidence
            }

            // An LLM rewrite resets the jev verdict so it gets judged again.
            val email = app.emails.list(user.id, null, null, false, 10, 0).first.first { it.email.subject == "Members only offer" }.email
            val llmDeal = com.discounteer.extract.DealCandidate(
                com.discounteer.extract.DealKind.COUPON, "20% off for members", "", "MEMBER20", 20.0, null, null, null, null, false, 15, "", 0.9,
            )
            app.dealService.applyLlm(email, com.discounteer.extract.LlmResult(true, false, listOf(llmDeal)))
            app.jev.status().pending shouldBe 1
            app.jev.runBatch() shouldBe 1
            app.deals.list(user.id, DealFilter(exclusive = null)).first.first { it.code == "MEMBER20" }.isExclusive.shouldBeTrue()
        }
    }

    test("does nothing while jev is unreachable, and gives up on a deal after three server errors") {
        val app = TestDb.app(TestDb.fresh())
        val user = TestDb.user(app)
        val acct = TestDb.account(app, user)
        app.ingest.ingest(acct, user, mail("1", "Deal", "<p>Members only: code ABC123 for 10% off.</p>"), "INBOX", 1, false)
        app.settings.saveJev(JevConfig(enabled = true, baseUrl = "http://127.0.0.1:9"), null)
        app.jev.runBatch() shouldBe 0
        app.jev.status().let { it.available.shouldBeFalse(); it.pending shouldBe 1 }

        FakeJev(failWith = 500).use { jev ->
            app.settings.saveJev(JevConfig(enabled = true, baseUrl = jev.http.base), null)
            repeat(3) { app.jev.runBatch() shouldBe 0 }
            app.jev.status().pending shouldBe 0 // stopped retrying
            jev.requests.size shouldBe 3
        }
    }
})
