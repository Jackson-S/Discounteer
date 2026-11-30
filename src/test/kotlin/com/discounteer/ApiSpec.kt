package com.discounteer

import com.discounteer.web.apiJson
import com.discounteer.web.discounteer
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@EnabledIf(DatabaseAvailable::class)
class ApiSpec : FunSpec({

    fun ApplicationTestBuilder.browser(): HttpClient = createClient { install(HttpCookies) }

    suspend fun HttpClient.send(method: String, path: String, body: String? = null, csrf: Boolean = true): HttpResponse {
        val block: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            if (csrf) header("X-Discounteer", "1")
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }
        return when (method) {
            "POST" -> post(path, block)
            "PUT" -> put(path, block)
            "PATCH" -> patch(path, block)
            else -> get(path, block)
        }
    }

    suspend fun HttpResponse.json(): JsonObject = apiJson.parseToJsonElement(bodyAsText()).jsonObject

    test("first user becomes admin, CSRF header is enforced, registration then closes") {
        val app = TestDb.app(TestDb.fresh())
        testApplication {
            application { discounteer(app) }
            val c = browser()
            c.get("/api/auth/state").json()["hasUsers"].toString() shouldBe "false"

            c.send("POST", "/api/auth/register", """{"email":"a@x.test","password":"long-password-1"}""", csrf = false).status shouldBe HttpStatusCode.Forbidden
            val reg = c.send("POST", "/api/auth/register", """{"email":"a@x.test","password":"long-password-1","timezone":"Australia/Sydney"}""")
            reg.status shouldBe HttpStatusCode.OK
            reg.json()["isAdmin"].toString() shouldBe "true"
            c.get("/api/me").status shouldBe HttpStatusCode.OK

            val other = browser()
            other.send("POST", "/api/auth/register", """{"email":"b@x.test","password":"long-password-2"}""").status shouldBe HttpStatusCode.Forbidden
            other.get("/api/deals").status shouldBe HttpStatusCode.Unauthorized
        }
    }

    test("login, deals, senders, round-up and admin endpoints") {
        val app = TestDb.app(TestDb.fresh())
        val user = TestDb.user(app, email = "me@x.test")
        val acct = TestDb.account(app, user)
        app.ingest.ingest(
            acct, user,
            com.discounteer.mail.ParsedMail(
                "<1@s>", "deals@shop.example", "Shop", "Welcome", java.time.Instant.now(), null, "<https://shop.example/u>", null,
                "<p>Thanks for subscribing! Code HELLO10 for 10% off.</p>", 10,
            ),
            "INBOX", 1, false,
        )
        testApplication {
            application { discounteer(app) }
            val c = browser()
            c.send("POST", "/api/auth/login", """{"email":"me@x.test","password":"nope"}""").status shouldBe HttpStatusCode.Unauthorized
            c.send("POST", "/api/auth/login", """{"email":"ME@x.test","password":"password-123"}""").status shouldBe HttpStatusCode.OK

            val deals = c.get("/api/deals").json()
            deals["total"]!!.jsonPrimitive.int shouldBe 1
            val deal = deals["items"]!!.jsonArray.single().jsonObject
            deal["code"]!!.jsonPrimitive.content shouldBe "HELLO10"
            val dealId = deal["id"]!!.jsonPrimitive.content
            c.send("PATCH", "/api/deals/$dealId", """{"status":"used"}""").status shouldBe HttpStatusCode.OK
            c.get("/api/deals").json()["total"]!!.jsonPrimitive.int shouldBe 0
            c.get("/api/stats").json()["usedDeals"]!!.jsonPrimitive.int shouldBe 1

            val senders = apiJson.parseToJsonElement(c.get("/api/senders").bodyAsText()).jsonArray
            val sid = senders.single().jsonObject["id"]!!.jsonPrimitive.content
            c.send("PATCH", "/api/senders/$sid", """{"engagementEnabled":false}""").status shouldBe HttpStatusCode.OK

            val emails = c.get("/api/emails").json()
            val emailId = emails["items"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
            c.get("/api/emails/$emailId").json()["deals"]!!.jsonArray.size shouldBe 1
            c.send("POST", "/api/emails/$emailId/reprocess").status shouldBe HttpStatusCode.OK

            val rs = c.send(
                "PUT", "/api/roundup",
                """{"enabled":true,"frequency":"weekly","intervalHours":6,"hourOfDay":7,"dayOfWeek":1,"dayOfMonth":1,"toAddress":"me@x.test",
                   "sendAccountId":${acct.id},"exclusiveOnly":true,"minConfidence":0.5,"includeExpiring":true,"sendEmpty":false}""",
            )
            rs.status shouldBe HttpStatusCode.OK
            rs.json()["description"]!!.jsonPrimitive.content shouldBe "weekly on Monday at 07:00"
            c.get("/api/roundup/preview").bodyAsText() shouldContain "Discounteer round-up"

            val custom = c.send(
                "PUT", "/api/roundup",
                """{"enabled":true,"frequency":"custom","intervalHours":6,"hourOfDay":7,"dayOfWeek":1,"dayOfMonth":1,"toAddress":"me@x.test",
                   "sendAccountId":null,"exclusiveOnly":true,"minConfidence":0.5,"includeExpiring":true,"sendEmpty":false,
                   "customDays":[6,7],"customTimes":["18:30","09:00"]}""",
            )
            custom.status shouldBe HttpStatusCode.OK
            custom.json()["description"]!!.jsonPrimitive.content shouldBe "weekends at 09:00 and 18:30"
            c.send(
                "PUT", "/api/roundup",
                """{"enabled":true,"frequency":"custom","intervalHours":6,"hourOfDay":7,"dayOfWeek":1,"dayOfMonth":1,"toAddress":"",
                   "sendAccountId":null,"exclusiveOnly":true,"minConfidence":0.5,"includeExpiring":true,"sendEmpty":false,
                   "customDays":[1],"customTimes":["25:00"]}""",
            ).status shouldBe HttpStatusCode.BadRequest

            c.get("/api/accounts").bodyAsText().let { it shouldContain "Burner"; (it.contains("password", ignoreCase = true) && it.contains("pw\"")) shouldBe false }

            val admin = c.get("/api/admin/settings").json()
            admin["registrationOpen"].toString() shouldBe "false"
            c.send("PUT", "/api/admin/settings", """{"registrationOpen":true,"llm":{"enabled":true,"baseUrl":"http://127.0.0.1:9/v1","model":"m","apiKey":"k"}}""")
                .json()["llm"]!!.jsonObject["apiKeySet"].toString() shouldBe "true"
            c.send("PUT", "/api/me", """{"displayName":"Me","timezone":"Mars/Base","engagementEnabled":true,"clickProbability":0.5,"autoConfirm":true,"rescueSpam":true,"retentionDays":90}""")
                .status shouldBe HttpStatusCode.BadRequest

            c.get("/some/client/route").status shouldBe HttpStatusCode.OK // SPA fallback
            c.get("/api/nope").status shouldBe HttpStatusCode.NotFound
        }
    }
})
