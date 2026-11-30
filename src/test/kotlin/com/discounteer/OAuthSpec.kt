package com.discounteer

import com.discounteer.mail.OAuthException
import com.discounteer.mail.OAuthProvider
import com.discounteer.mail.OAuthService
import com.discounteer.repo.RoundupSettings
import com.discounteer.repo.Security
import com.discounteer.security.sha256
import com.discounteer.web.discounteer
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetupTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.util.Base64
import java.util.Properties
import java.util.concurrent.ConcurrentLinkedQueue

class MicrosoftTenantSpec : FunSpec({
    test("the Microsoft authority follows the 'accounts allowed' setting, and error descriptions are shown") {
        val db = if (TestDb.available) TestDb.fresh() else null
        if (db == null) return@test
        val app = TestDb.app(db)
        val user = TestDb.user(app)
        app.settings.saveOAuthClient("microsoft", "ms-client", "ms-secret", "consumers")
        app.oauth.authorizationUrl(OAuthProvider.MICROSOFT, user.id, null) shouldStartWith
            "https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize?"
        app.settings.saveOAuthClient("microsoft", "ms-client", null, null) // keeps tenant
        app.settings.oauthClient("microsoft").let { it.tenant shouldBe "consumers"; it.clientSecret shouldBe "ms-secret" }
        shouldThrow<IllegalArgumentException> { app.settings.saveOAuthClient("microsoft", "x", null, "evil/../path") }
        shouldThrow<IllegalArgumentException> { app.settings.saveOAuthClient("microsoft", "x", "41155809-9abc-4def-8123-456789abcdef", null) }.message!! shouldContain "Secret ID"
        shouldThrow<IllegalArgumentException> { app.settings.saveOAuthClient("microsoft", "x", "gSO******************", null) }.message!! shouldContain "masked"
        app.settings.saveOAuthClient("microsoft", "x", "gSO8Q~abcdefghijklmnopqrstuvwxyz0123456", null)
        val e = shouldThrow<OAuthException> {
            app.oauth.handleCallback("microsoft", user.id, "s", null, "invalid_request", "AADSTS9002331: Application is configured for use by Microsoft Account users only. Please use the /consumers endpoint.")
        }
        e.message!! shouldContain "AADSTS9002331"
        e.message!! shouldContain "Accounts allowed"
    }
})

class IdTokenSpec : FunSpec({
    fun jwt(json: String) = "eyJhbGciOiJub25lIn0." + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray()) + ".sig"

    test("email is read from the ID token, falling back to preferred_username") {
        OAuthService.emailFromIdToken(jwt("""{"email":"Me@Gmail.com","sub":"1"}""")) shouldBe "me@gmail.com"
        OAuthService.emailFromIdToken(jwt("""{"preferred_username":"me@outlook.com"}""")) shouldBe "me@outlook.com"
        OAuthService.emailFromIdToken(jwt("""{"preferred_username":"not-an-email"}""")) shouldBe null
        OAuthService.emailFromIdToken("garbage") shouldBe null
    }
})

/** A fake OAuth token endpoint that behaves like Google's. */
private class FakeTokenServer(email: String) : AutoCloseable {
    val requests = ConcurrentLinkedQueue<Map<String, String>>()
    var nextAccessToken = "at-1"
    var expectedVerifierHash: String? = null
    private val idToken = "h." + Base64.getUrlEncoder().withoutPadding().encodeToString("""{"email":"$email"}""".toByteArray()) + ".s"
    val http = FakeHttp(
        mapOf(
            "/token" to { ex ->
                val form = ex.requestBody.readBytes().toString(Charsets.UTF_8).split("&").associate {
                    val (k, v) = it.split("=", limit = 2); k to URLDecoder.decode(v, Charsets.UTF_8)
                }
                requests += form
                when {
                    form["client_secret"] != "the-secret" -> Triple(401, emptyMap(), """{"error":"invalid_client"}""")
                    form["grant_type"] == "authorization_code" -> {
                        val hash = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(form["code_verifier"]!!.toByteArray()))
                        if (hash != expectedVerifierHash) Triple(400, emptyMap(), """{"error":"invalid_grant","error_description":"PKCE mismatch"}""")
                        else Triple(200, emptyMap(), """{"access_token":"$nextAccessToken","refresh_token":"rt-1","expires_in":3599,"id_token":"$idToken"}""")
                    }
                    form["refresh_token"] == "rt-revoked" -> Triple(400, emptyMap(), """{"error":"invalid_grant","error_description":"Token has been expired or revoked."}""")
                    else -> Triple(200, emptyMap(), """{"access_token":"$nextAccessToken","expires_in":3599}""")
                }
            },
        ),
    )
    override fun close() = http.close()
}

@EnabledIf(DatabaseAvailable::class)
class OAuthSpec : FunSpec({
    val green = GreenMail(ServerSetupTest.SMTP_IMAP.map { it.dynamicPort() }.toTypedArray())
    beforeSpec { green.start() }
    afterSpec { green.stop() }
    beforeEach { green.purgeEmailFromAllMailboxes() }

    fun query(url: String) = URI(url).rawQuery.split("&").associate {
        val (k, v) = it.split("=", limit = 2); k to URLDecoder.decode(v, Charsets.UTF_8)
    }

    test("connect a Gmail mailbox: PKCE flow, single-use state, cached and refreshed tokens, revoked tokens") {
        FakeTokenServer("burner@gmail.com").use { tokens ->
            val app = App(TestDb.config(), TestDb.fresh()) { it.copy(tokenUrl = "${tokens.http.base}/token") }
            val user = TestDb.user(app)
            val other = app.users.create("other@x.test", "x", "", false, "UTC")

            shouldThrow<OAuthException> { app.oauth.authorizationUrl(OAuthProvider.GOOGLE, user.id, null) }.message!! shouldContain "isn't set up"
            app.settings.saveOAuthClient("google", "the-client", "the-secret")

            val url = app.oauth.authorizationUrl(OAuthProvider.GOOGLE, user.id, null)
            url shouldStartWith "https://accounts.google.com/o/oauth2/v2/auth?"
            val q = query(url)
            q["client_id"] shouldBe "the-client"
            q["redirect_uri"] shouldBe "https://discounteer.test/api/oauth/google/callback"
            q["scope"] shouldBe "https://mail.google.com/ openid email"
            q["access_type"] shouldBe "offline"
            q["code_challenge_method"] shouldBe "S256"
            tokens.expectedVerifierHash = q["code_challenge"]

            // Someone else's session can't complete this sign-in.
            shouldThrow<OAuthException> { app.oauth.handleCallback("google", other.id, q["state"], "code", null) }
            // ...and the state was consumed by that attempt, so start again.
            val q2 = query(app.oauth.authorizationUrl(OAuthProvider.GOOGLE, user.id, null))
            tokens.expectedVerifierHash = q2["code_challenge"]
            val connected = app.oauth.handleCallback("google", user.id, q2["state"], "the-code", null)
            connected.email shouldBe "burner@gmail.com"
            connected.created.shouldBeTrue()
            shouldThrow<OAuthException> { app.oauth.handleCallback("google", user.id, q2["state"], "the-code", null) }.message!! shouldContain "expired"

            val acct = app.accounts.byId(connected.accountId)!!
            acct.authType shouldBe "oauth_google"
            acct.imapHost shouldBe "imap.gmail.com"
            acct.smtpHost shouldBe "smtp.gmail.com"
            app.secrets.decrypt(acct.imapPasswordEnc) shouldBe "rt-1"

            // Cached token is reused; an expired one is refreshed with the refresh token.
            app.oauth.accessToken(acct) shouldBe "at-1"
            tokens.requests.size shouldBe 1
            app.db.update("UPDATE mail_accounts SET oauth_expires_at = now() - interval '1 minute' WHERE id = ?", acct.id)
            tokens.nextAccessToken = "at-2"
            app.oauth.accessToken(acct) shouldBe "at-2"
            tokens.requests.last()["grant_type"] shouldBe "refresh_token"
            tokens.requests.last()["refresh_token"] shouldBe "rt-1"
            app.secrets.decrypt(app.accounts.byId(acct.id)!!.imapPasswordEnc) shouldBe "rt-1" // kept when not rotated

            // Signing in again with the same address updates the mailbox instead of duplicating it.
            val q3 = query(app.oauth.authorizationUrl(OAuthProvider.GOOGLE, user.id, null))
            tokens.expectedVerifierHash = q3["code_challenge"]
            app.oauth.handleCallback("google", user.id, q3["state"], "code", null).created shouldBe false
            app.accounts.list(user.id).size shouldBe 1

            // A revoked refresh token asks the user to reconnect.
            app.db.update("UPDATE mail_accounts SET imap_password_enc = ?, oauth_expires_at = now() - interval '1 minute' WHERE id = ?", app.secrets.encrypt("rt-revoked"), acct.id)
            shouldThrow<OAuthException> { app.oauth.accessToken(acct) }.reconnectNeeded.shouldBeTrue()
            app.accounts.byId(acct.id)!!.lastError!! shouldContain "Reconnect"

            shouldThrow<OAuthException> { app.oauth.handleCallback("google", user.id, "x", null, "access_denied") }.message shouldBe "Sign-in was cancelled."
        }
    }

    test("OAuth mailboxes log in to IMAP and SMTP with XOAUTH2") {
        val app = TestDb.app(TestDb.fresh())
        val user = TestDb.user(app)
        // GreenMail accepts an XOAUTH2 login when the token matches the user's password.
        val gm = green.setUser("burner@gmail.com", "burner@gmail.com", "access-token-123")
        gm.deliver(MimeMessage(Session.getInstance(Properties())).apply {
            setFrom(InternetAddress("deals@shop.example", "Shop"))
            setRecipients(Message.RecipientType.TO, "burner@gmail.com")
            subject = "Welcome"
            setHeader("List-Unsubscribe", "<https://shop.example/u>")
            setContent("<p>Thanks for subscribing! Code HELLO10 for 10% off.</p>", "text/html; charset=utf-8")
        })
        val base = TestDb.account(app, user, green.imap.port, green.smtp.port, username = "burner@gmail.com")
        app.db.update(
            "UPDATE mail_accounts SET auth_type = 'oauth_google', imap_password_enc = ?, oauth_access_enc = ?, oauth_expires_at = ? WHERE id = ?",
            app.secrets.encrypt("refresh"), app.secrets.encrypt("access-token-123"), Instant.now().plusSeconds(3000), base.id,
        )
        val acct = app.accounts.byId(base.id)!!
        app.mailAuth.imap(acct).oauth.shouldBeTrue()

        app.poller.poll(acct).newEmails shouldBe 1

        app.roundups.save(RoundupSettings(user.id, enabled = true, toAddress = "me@x.test", sendAccountId = acct.id))
        app.roundup.sendNow(user, app.roundups.get(user.id)) shouldStartWith "Sent 1 deal"
        green.waitForIncomingEmail(5000, 2).shouldBeTrue()

        // A wrong token is rejected by the server.
        app.db.update("UPDATE mail_accounts SET oauth_access_enc = ? WHERE id = ?", app.secrets.encrypt("wrong-token"), acct.id)
        runCatching { app.poller.poll(app.accounts.byId(acct.id)!!) }.isFailure.shouldBeTrue()
        Security.NONE shouldBe acct.imapSecurity
    }

    test("API: providers, start, callback redirects, and OAuth mailboxes keep their server settings on edit") {
        FakeTokenServer("burner@gmail.com").use { tokens ->
            val app = App(TestDb.config(), TestDb.fresh()) { it.copy(tokenUrl = "${tokens.http.base}/token") }
            TestDb.user(app, email = "me@x.test")
            testApplication {
                application { discounteer(app) }
                val c = createClient { install(HttpCookies); followRedirects = false }
                c.get("/api/oauth/google/callback?state=x&code=y").headers[HttpHeaders.Location] shouldBe "/login"
                c.post("/api/auth/login") { header("X-Discounteer", "1"); contentType(ContentType.Application.Json); setBody("""{"email":"me@x.test","password":"password-123"}""") }
                c.get("/api/oauth/providers").bodyAsText() shouldContain """"configured":false"""

                val put = c.put("/api/admin/settings") {
                    header("X-Discounteer", "1"); contentType(ContentType.Application.Json)
                    setBody("""{"registrationOpen":false,"llm":{"enabled":false,"baseUrl":"","model":""},"oauth":[{"provider":"google","clientId":"the-client","clientSecret":"the-secret"}]}""")
                }.bodyAsText()
                put shouldContain """"secretSet":true"""
                put shouldContain "https://discounteer.test/api/oauth/google/callback"
                put.contains("the-secret") shouldBe false

                val start = c.post("/api/oauth/google/start") { header("X-Discounteer", "1"); contentType(ContentType.Application.Json); setBody("{}") }.bodyAsText()
                val url = start.substringAfter("\"url\":\"").substringBefore("\"")
                val q = query(url.replace("\\u0026", "&"))
                tokens.expectedVerifierHash = q["code_challenge"]

                val bad = c.get("/api/oauth/google/callback?state=nope&code=y").headers[HttpHeaders.Location]!!
                bad shouldStartWith "/mailboxes?oauthError="
                val ok = c.get("/api/oauth/google/callback?state=${q["state"]}&code=the-code").headers[HttpHeaders.Location]!!
                ok shouldBe "/mailboxes?connected=burner%40gmail.com"

                val acct = app.accounts.list(app.users.byEmail("me@x.test")!!.id).single()
                c.put("/api/accounts/${acct.id}") {
                    header("X-Discounteer", "1"); contentType(ContentType.Application.Json)
                    setBody("""{"label":"Deals Gmail","imapHost":"evil.example","imapUsername":"x","imapPassword":"x","enabled":true,"initialSyncDays":7}""")
                }.status shouldBe HttpStatusCode.OK
                app.accounts.byId(acct.id)!!.let {
                    it.label shouldBe "Deals Gmail"
                    it.imapHost shouldBe "imap.gmail.com"
                    it.initialSyncDays shouldBe 7
                    app.secrets.decrypt(it.imapPasswordEnc) shouldBe "rt-1"
                }.shouldNotBeNull()
            }
        }
    }
})

