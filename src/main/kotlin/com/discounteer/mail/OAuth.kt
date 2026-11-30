package com.discounteer.mail

import com.discounteer.repo.AccountRepo
import com.discounteer.repo.MailAccount
import com.discounteer.repo.OAuthStateRepo
import com.discounteer.repo.Security
import com.discounteer.security.SecretBox
import com.discounteer.security.sha256
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** A mail provider that requires OAuth 2.0 (XOAUTH2) instead of passwords for IMAP/SMTP. */
data class OAuthProvider(
    val id: String, // "google" | "microsoft"
    val name: String,
    val authUrl: String,
    val tokenUrl: String,
    val scopes: List<String>,
    val extraAuthParams: Map<String, String>,
    val imapHost: String,
    val imapPort: Int,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpSecurity: Security,
) {
    val authType get() = "oauth_$id"

    companion object {
        val GOOGLE = OAuthProvider(
            id = "google", name = "Google",
            authUrl = "https://accounts.google.com/o/oauth2/v2/auth",
            tokenUrl = "https://oauth2.googleapis.com/token",
            scopes = listOf("https://mail.google.com/", "openid", "email"),
            // offline + consent so Google always returns a refresh token
            extraAuthParams = mapOf("access_type" to "offline", "prompt" to "consent"),
            imapHost = "imap.gmail.com", imapPort = 993, smtpHost = "smtp.gmail.com", smtpPort = 465, smtpSecurity = Security.SSL,
        )
        val MICROSOFT = OAuthProvider(
            id = "microsoft", name = "Microsoft",
            authUrl = "https://login.microsoftonline.com/common/oauth2/v2.0/authorize",
            tokenUrl = "https://login.microsoftonline.com/common/oauth2/v2.0/token",
            scopes = listOf(
                "https://outlook.office.com/IMAP.AccessAsUser.All", "https://outlook.office.com/SMTP.Send",
                "offline_access", "openid", "email",
            ),
            extraAuthParams = mapOf("prompt" to "select_account"),
            imapHost = "outlook.office365.com", imapPort = 993, smtpHost = "smtp.office365.com", smtpPort = 587, smtpSecurity = Security.STARTTLS,
        )
        val ALL = listOf(GOOGLE, MICROSOFT)
        fun byId(id: String) = ALL.firstOrNull { it.id == id }
        fun byAuthType(t: String) = ALL.firstOrNull { it.authType == t }
    }
}

/** [tenant] is Microsoft's authority: "common" (work/school + personal), "consumers" (personal only), "organizations", or a tenant ID. */
data class OAuthClient(val clientId: String, val clientSecret: String, val tenant: String = "common") {
    val configured get() = clientId.isNotBlank() && clientSecret.isNotBlank()
}

class OAuthException(message: String, val reconnectNeeded: Boolean = false) : Exception(message)

/**
 * Authorization-code flow with PKCE, token storage and refresh. Access tokens are cached encrypted in the
 * database and refreshed a minute before they expire; a revoked or expired refresh token marks the mailbox
 * as needing to be reconnected.
 */
class OAuthService(
    private val accounts: AccountRepo,
    private val states: OAuthStateRepo,
    private val secrets: SecretBox,
    private val publicUrl: String,
    private val clientFor: (OAuthProvider) -> OAuthClient,
    private val providerOverride: (OAuthProvider) -> OAuthProvider = { it },
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
) {
    private val log = LoggerFactory.getLogger(OAuthService::class.java)
    private val random = SecureRandom()
    private val refreshLocks = ConcurrentHashMap<Long, Any>()

    fun redirectUri(p: OAuthProvider) = "$publicUrl/api/oauth/${p.id}/callback"

    /** Applies test overrides and, for Microsoft, the configured tenant/authority. */
    private fun resolve(provider: OAuthProvider): OAuthProvider {
        val p = providerOverride(provider)
        if (p.id != "microsoft") return p
        val tenant = clientFor(provider).tenant.trim().ifBlank { "common" }
        return p.copy(authUrl = p.authUrl.replace("/common/", "/$tenant/"), tokenUrl = p.tokenUrl.replace("/common/", "/$tenant/"))
    }

    /** Builds the provider's consent URL and remembers state + PKCE verifier for the callback. */
    fun authorizationUrl(provider: OAuthProvider, userId: Long, reconnectAccountId: Long?): String {
        val p = resolve(provider)
        val client = clientFor(provider)
        if (!client.configured) throw OAuthException("${p.name} sign-in isn't set up yet. An admin needs to add the OAuth client under Admin.")
        val state = randomToken()
        val verifier = randomToken() + randomToken()
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier.toByteArray()))
        states.save(OAuthStateRepo.State(state, userId, p.id, verifier, reconnectAccountId), Instant.now().plus(Duration.ofMinutes(15)))
        val params = linkedMapOf(
            "client_id" to client.clientId,
            "redirect_uri" to redirectUri(p),
            "response_type" to "code",
            "scope" to p.scopes.joinToString(" "),
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
        ) + p.extraAuthParams
        return p.authUrl + "?" + form(params)
    }

    data class Connected(val accountId: Long, val email: String, val created: Boolean)

    /** Handles the redirect back from the provider: exchanges the code and creates or updates the mailbox. */
    fun handleCallback(providerId: String, sessionUserId: Long, state: String?, code: String?, error: String?, errorDescription: String? = null): Connected {
        if (error != null) {
            if (error == "access_denied") throw OAuthException("Sign-in was cancelled.")
            val detail = errorDescription?.lineSequence()?.firstOrNull()?.take(400)
            val hint = if (providerId == "microsoft" && detail != null && Regex("(?i)consumers|userAudience|AADSTS9002331|AADSTS50194|AADSTS700016").containsMatchIn(detail)) {
                " Check \"Accounts allowed\" under Admin → Mailbox sign-in → Microsoft matches your app registration."
            } else ""
            throw OAuthException("The provider returned an error: $error" + (detail?.let { " ($it)" } ?: "") + "." + hint)
        }
        val saved = state?.let { states.consume(it) } ?: throw OAuthException("This sign-in link has expired. Please try again.")
        if (saved.userId != sessionUserId || saved.provider != providerId) throw OAuthException("This sign-in belongs to a different session. Please try again.")
        val provider = OAuthProvider.byId(providerId) ?: throw OAuthException("Unknown provider")
        val p = resolve(provider)
        if (code.isNullOrBlank()) throw OAuthException("No authorization code was returned.")

        val tokens = tokenRequest(
            p, clientFor(provider),
            mapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirectUri(p), "code_verifier" to saved.codeVerifier),
        )
        val refresh = tokens.refreshToken
            ?: throw OAuthException("${p.name} didn't return a refresh token. Remove Discounteer's access in your account's security settings and connect again.")
        val email = tokens.email ?: throw OAuthException("${p.name} didn't say which email address was connected.")

        val existing = saved.accountId?.let { accounts.byIdForUser(it, saved.userId) } ?: accounts.byUsername(saved.userId, email)
        if (existing != null) {
            if (saved.accountId != null && !existing.imapUsername.equals(email, ignoreCase = true)) {
                throw OAuthException("You signed in as $email, but this mailbox is ${existing.imapUsername}. Sign in with that account instead.")
            }
            accounts.update(existing.copy(authType = p.authType, imapHost = p.imapHost, imapPort = p.imapPort, imapSecurity = Security.SSL, imapUsername = email,
                smtpHost = p.smtpHost, smtpPort = p.smtpPort, smtpSecurity = p.smtpSecurity, smtpUsername = null, smtpPasswordEnc = null))
            accounts.saveTokens(existing.id, secrets.encrypt(refresh), secrets.encrypt(tokens.accessToken), tokens.expiresAt)
            return Connected(existing.id, email, created = false)
        }
        val id = accounts.create(
            MailAccount(
                id = 0, userId = saved.userId, label = "${p.name}: $email", imapHost = p.imapHost, imapPort = p.imapPort,
                imapSecurity = Security.SSL, imapUsername = email, imapPasswordEnc = secrets.encrypt(refresh), inboxFolder = "INBOX",
                spamFolder = null, smtpHost = p.smtpHost, smtpPort = p.smtpPort, smtpSecurity = p.smtpSecurity, smtpUsername = null,
                smtpPasswordEnc = null, smtpFrom = email, enabled = true, initialSyncDays = 14, lastPolledAt = null, lastError = null,
                authType = p.authType, oauthAccessEnc = secrets.encrypt(tokens.accessToken), oauthExpiresAt = tokens.expiresAt,
            ),
        )
        return Connected(id, email, created = true)
    }

    /** A valid access token for an OAuth mailbox, refreshing it if needed. */
    fun accessToken(account: MailAccount): String {
        val provider = OAuthProvider.byAuthType(account.authType) ?: throw OAuthException("Not an OAuth mailbox")
        val lock = refreshLocks.computeIfAbsent(account.id) { Any() }
        synchronized(lock) {
            val current = accounts.byId(account.id) ?: account
            val cached = current.oauthAccessEnc
            if (cached != null && current.oauthExpiresAt != null && current.oauthExpiresAt.isAfter(Instant.now().plusSeconds(60))) {
                return secrets.decrypt(cached)
            }
            val refresh = secrets.decrypt(current.imapPasswordEnc)
            val p = resolve(provider)
            val tokens = try {
                tokenRequest(p, clientFor(provider), mapOf("grant_type" to "refresh_token", "refresh_token" to refresh))
            } catch (e: OAuthException) {
                if (e.reconnectNeeded) accounts.markPolled(account.id, "${p.name} sign-in expired or was revoked. Reconnect this mailbox.")
                throw e
            }
            // Microsoft rotates refresh tokens; Google usually doesn't send a new one.
            accounts.saveTokens(account.id, tokens.refreshToken?.let { secrets.encrypt(it) }, secrets.encrypt(tokens.accessToken), tokens.expiresAt)
            return tokens.accessToken
        }
    }

    private data class Tokens(val accessToken: String, val refreshToken: String?, val expiresAt: Instant, val email: String?)

    private fun tokenRequest(p: OAuthProvider, client: OAuthClient, params: Map<String, String>): Tokens {
        if (!client.configured) throw OAuthException("${p.name} sign-in isn't set up. An admin needs to add the OAuth client under Admin.")
        val body = form(params + mapOf("client_id" to client.clientId, "client_secret" to client.clientSecret))
        val req = HttpRequest.newBuilder(URI(p.tokenUrl)).timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val res = try {
            http.send(req, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            throw OAuthException("Couldn't reach ${p.name}: ${e.message ?: e::class.simpleName}")
        }
        val json = runCatching { Json.parseToJsonElement(res.body()).jsonObject }.getOrNull()
        if (res.statusCode() !in 200..299 || json == null) {
            val err = json?.str("error")
            val desc = json?.str("error_description")
            log.warn("{} token request failed: HTTP {} {} {}", p.name, res.statusCode(), err, desc)
            throw OAuthException(
                "${p.name} rejected the request: ${desc ?: err ?: "HTTP ${res.statusCode()}"}",
                reconnectNeeded = err == "invalid_grant",
            )
        }
        val access = json.str("access_token") ?: throw OAuthException("${p.name} returned no access token")
        val expiresIn = json["expires_in"]?.jsonPrimitive?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() } ?: 3600
        return Tokens(access, json.str("refresh_token"), Instant.now().plusSeconds(expiresIn), json.str("id_token")?.let(::emailFromIdToken))
    }

    private fun randomToken(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

    companion object {
        /**
         * Reads the email claim from an ID token. The token comes straight from the provider's token endpoint
         * over TLS in exchange for our client secret, so its signature doesn't need separate verification here.
         */
        fun emailFromIdToken(idToken: String): String? {
            val payload = idToken.split('.').getOrNull(1) ?: return null
            val json = runCatching { Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(payload.padEnd((payload.length + 3) / 4 * 4, '=')))).jsonObject }
                .getOrNull() ?: return null
            return (json.str("email") ?: json.str("preferred_username"))?.takeIf { it.contains('@') }?.lowercase()
        }

        fun form(params: Map<String, String>) = params.entries.joinToString("&") {
            URLEncoder.encode(it.key, Charsets.UTF_8) + "=" + URLEncoder.encode(it.value, Charsets.UTF_8)
        }

        private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }
}

/** Resolves the IMAP/SMTP credentials for a mailbox: a stored password, or a fresh OAuth access token. */
class MailAuth(private val secrets: SecretBox, private val oauth: OAuthService) {
    fun imap(a: MailAccount): ImapSettings = if (a.isOAuth) {
        ImapSettings(a.imapHost, a.imapPort, a.imapSecurity, a.imapUsername, oauth.accessToken(a), oauth = true)
    } else {
        ImapSettings(a.imapHost, a.imapPort, a.imapSecurity, a.imapUsername, secrets.decrypt(a.imapPasswordEnc))
    }

    fun smtp(a: MailAccount): SmtpSettings? {
        if (!a.hasSmtp) return null
        val from = a.smtpFrom?.ifBlank { null } ?: a.imapUsername
        return if (a.isOAuth) {
            SmtpSettings(a.smtpHost!!, a.smtpPort!!, a.smtpSecurity ?: Security.SSL, a.imapUsername, oauth.accessToken(a), from, oauth = true)
        } else {
            SmtpSettings(
                host = a.smtpHost!!, port = a.smtpPort!!, security = a.smtpSecurity ?: Security.STARTTLS,
                username = a.smtpUsername?.ifBlank { null } ?: a.imapUsername,
                password = a.smtpPasswordEnc?.let { secrets.decrypt(it) } ?: secrets.decrypt(a.imapPasswordEnc),
                from = from,
            )
        }
    }
}
