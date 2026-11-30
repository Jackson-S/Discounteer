package com.discounteer.web

import com.discounteer.App
import com.discounteer.extract.LlmClient
import com.discounteer.extract.LlmConfig
import com.discounteer.mail.Imap
import com.discounteer.mail.ImapSettings
import com.discounteer.mail.Smtp
import com.discounteer.mail.SmtpSettings
import com.discounteer.repo.DealFilter
import com.discounteer.repo.MailAccount
import com.discounteer.repo.RoundupSettings
import com.discounteer.repo.Security
import com.discounteer.repo.User
import com.discounteer.roundup.Schedule
import com.discounteer.security.Passwords
import com.discounteer.security.Tokens
import io.ktor.http.Cookie
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

const val SESSION_COOKIE = "discounteer_session"
const val CSRF_HEADER = "X-Discounteer"
private val SESSION_TTL: Duration = Duration.ofDays(30)
private val DUMMY_HASH: String by lazy { Passwords.hash("not-a-real-password") }
private val EMAIL_RE = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

private fun bad(msg: String): Nothing = throw ApiError(HttpStatusCode.BadRequest, msg)
private fun notFound(): Nothing = throw ApiError(HttpStatusCode.NotFound, "Not found")

/** Simple per-email login throttle: 5 failures lock the address for 5 minutes. */
private object LoginThrottle {
    private data class Entry(val failures: Int, val lockedUntil: Instant?)
    private val map = ConcurrentHashMap<String, Entry>()
    fun check(email: String) {
        val e = map[email.lowercase()] ?: return
        if (e.lockedUntil != null && e.lockedUntil.isAfter(Instant.now())) throw ApiError(HttpStatusCode.TooManyRequests, "Too many attempts, try again in a few minutes")
    }
    fun fail(email: String) {
        map.compute(email.lowercase()) { _, old ->
            val n = (old?.failures ?: 0) + 1
            Entry(if (n >= 5) 0 else n, if (n >= 5) Instant.now().plusSeconds(300) else null)
        }
    }
    fun ok(email: String) { map.remove(email.lowercase()) }
}

/** Mutating requests must carry a custom header; browsers will not send it cross-site without CORS approval. */
fun ApplicationCall.checkCsrf() {
    val m = request.httpMethod
    if (m != HttpMethod.Get && m != HttpMethod.Head && request.headers[CSRF_HEADER] == null) {
        throw ApiError(HttpStatusCode.Forbidden, "Missing $CSRF_HEADER header")
    }
}

private fun ApplicationCall.sessionUser(app: App): User? {
    val token = request.cookies[SESSION_COOKIE] ?: return null
    return app.sessions.userFor(Tokens.hash(token))
}

fun ApplicationCall.requireUser(app: App): User {
    checkCsrf()
    return sessionUser(app) ?: throw ApiError(HttpStatusCode.Unauthorized, "Not signed in")
}

fun ApplicationCall.requireAdmin(app: App): User {
    val u = requireUser(app)
    if (!u.isAdmin) throw ApiError(HttpStatusCode.Forbidden, "Admins only")
    return u
}

private fun ApplicationCall.startSession(app: App, user: User) {
    val token = Tokens.newToken()
    app.sessions.create(user.id, Tokens.hash(token), Instant.now().plus(SESSION_TTL))
    response.cookies.append(
        Cookie(
            name = SESSION_COOKIE, value = token, maxAge = SESSION_TTL.seconds.toInt(), path = "/", httpOnly = true,
            secure = app.config.cookieSecure, extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

private fun ApplicationCall.idParam(name: String = "id"): Long = parameters[name]?.toLongOrNull() ?: bad("Invalid $name")
private fun ApplicationCall.q(name: String): String? = request.queryParameters[name]?.takeIf { it.isNotBlank() }

private fun validZone(tz: String): String = runCatching { ZoneId.of(tz).id }.getOrElse { bad("Unknown timezone: $tz") }
private fun validPassword(p: String) { if (p.length < 10) bad("Password must be at least 10 characters") }

fun Route.api(app: App) {
    get("/health") { call.respond(HealthDto("ok", "0.1.0")) }

    // ---------- auth ----------
    get("/auth/state") {
        val user = call.sessionUser(app)
        val hasUsers = app.users.count() > 0
        call.respond(AuthStateDto(hasUsers, !hasUsers || app.settings.registrationOpen(), user?.dto()))
    }
    post("/auth/register") {
        call.checkCsrf()
        val body = call.receive<RegisterDto>()
        val first = app.users.count() == 0L
        if (!first && !app.settings.registrationOpen()) throw ApiError(HttpStatusCode.Forbidden, "Registration is closed. Ask an admin for an account.")
        if (!EMAIL_RE.matches(body.email.trim())) bad("Enter a valid email address")
        validPassword(body.password)
        if (app.users.byEmail(body.email) != null) bad("An account with that email already exists")
        val user = app.users.create(body.email, Passwords.hash(body.password), body.displayName, isAdmin = first, timezone = validZone(body.timezone))
        call.startSession(app, user)
        call.respond(user.dto())
    }
    post("/auth/login") {
        call.checkCsrf()
        val body = call.receive<LoginDto>()
        LoginThrottle.check(body.email)
        val user = app.users.byEmail(body.email)
        // Hash even for unknown emails so response time doesn't reveal which accounts exist.
        val ok = withContext(Dispatchers.Default) { Passwords.verify(body.password, user?.passwordHash ?: DUMMY_HASH) }
        if (user == null || !ok) {
            LoginThrottle.fail(body.email)
            throw ApiError(HttpStatusCode.Unauthorized, "Wrong email or password")
        }
        LoginThrottle.ok(body.email)
        call.startSession(app, user)
        call.respond(user.dto())
    }
    post("/auth/logout") {
        call.checkCsrf()
        call.request.cookies[SESSION_COOKIE]?.let { app.sessions.delete(Tokens.hash(it)) }
        call.response.cookies.append(Cookie(SESSION_COOKIE, "", maxAge = 0, path = "/", httpOnly = true, secure = app.config.cookieSecure))
        call.respond(OkDto())
    }

    // ---------- me ----------
    get("/me") { call.respond(call.requireUser(app).dto()) }
    put("/me") {
        val user = call.requireUser(app)
        val b = call.receive<ProfileDto>()
        val updated = user.copy(
            displayName = b.displayName.trim().take(100), timezone = validZone(b.timezone), engagementEnabled = b.engagementEnabled,
            clickProbability = b.clickProbability.coerceIn(0.0, 1.0), autoConfirm = b.autoConfirm, rescueSpam = b.rescueSpam,
            retentionDays = b.retentionDays.coerceIn(0, 3650),
        )
        app.users.updateProfile(updated)
        if (b.applyEngagementToAllSenders) app.senders.setAllEngagement(user.id, b.engagementEnabled)
        call.respond(updated.dto())
    }
    put("/me/password") {
        val user = call.requireUser(app)
        val b = call.receive<PasswordDto>()
        if (!Passwords.verify(b.current, user.passwordHash)) bad("Current password is wrong")
        validPassword(b.new)
        app.users.updatePassword(user.id, Passwords.hash(b.new))
        call.respond(OkDto())
    }

    get("/stats") {
        val user = call.requireUser(app)
        val d = app.deals.stats(user.id)
        val e = app.engagement.stats(user.id)
        val accts = app.accounts.list(user.id)
        call.respond(
            StatsDto(
                d.active, d.exclusive, d.expiringSoon, d.used, d.codes, e.opens, e.clicks, e.pending, e.rescued, accts.size,
                accts.mapNotNull { it.lastPolledAt }.maxOrNull()?.toString(),
                accts.filter { it.lastError != null }.map { "${it.label.ifBlank { it.imapUsername }}: ${it.lastError}" },
            ),
        )
    }

    // ---------- deals ----------
    get("/deals") {
        val user = call.requireUser(app)
        val f = DealFilter(
            status = call.q("status") ?: "active",
            exclusive = when (call.q("exclusive")) { "false" -> false; "all" -> null; else -> true },
            kind = call.q("kind"),
            senderId = call.q("sender")?.toLongOrNull(),
            q = call.q("q"),
            includeExpired = call.q("expired") == "include",
            expiringWithinHours = call.q("expiring")?.toIntOrNull()?.coerceIn(1, 24 * 60),
            limit = call.q("limit")?.toIntOrNull()?.coerceIn(1, 200) ?: 60,
            offset = call.q("offset")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        )
        val (rows, total) = app.deals.list(user.id, f)
        call.respond(PageDto(rows.map { it.dto() }, total))
    }
    patch("/deals/{id}") {
        val user = call.requireUser(app)
        val b = call.receive<DealStatusDto>()
        if (b.status !in setOf("active", "used", "dismissed")) bad("Invalid status")
        if (app.deals.setStatus(call.idParam(), user.id, b.status) == 0) notFound()
        call.respond(OkDto())
    }

    // ---------- emails ----------
    get("/emails") {
        val user = call.requireUser(app)
        val (rows, total) = app.emails.list(
            user.id, call.q("q"), call.q("sender")?.toLongOrNull(), call.q("deals") == "only",
            call.q("limit")?.toIntOrNull()?.coerceIn(1, 200) ?: 50, call.q("offset")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        )
        call.respond(PageDto(rows.map { it.dto() }, total))
    }
    get("/emails/{id}") {
        val user = call.requireUser(app)
        val id = call.idParam()
        val email = app.emails.byIdForUser(id, user.id) ?: notFound()
        val (deals, _) = app.deals.list(user.id, DealFilter(status = "all", exclusive = null, includeExpired = true, emailId = id, limit = 100))
        val tasks = app.engagement.forEmail(id)
        val sum = com.discounteer.repo.EmailSummary(
            email, deals.firstOrNull()?.senderName ?: email.fromName.ifBlank { email.fromAddress }, deals.size,
            deals.count { it.isExclusive }, tasks.any { it.kind == "open" && it.status == "done" },
            tasks.count { it.kind != "open" && it.status == "done" },
        )
        call.respond(
            EmailDetailDto(
                sum.dto(), email.htmlBody, email.textBody, email.listUnsubscribe, email.listId, email.llmAt?.toString(), email.llmError,
                deals.map { it.dto() }, tasks.map { it.dto() },
            ),
        )
    }
    post("/emails/{id}/reprocess") {
        val user = call.requireUser(app)
        val email = app.emails.byIdForUser(call.idParam(), user.id) ?: notFound()
        val ex = app.dealService.reprocess(email, user)
        call.respond(OkDto(message = "Found ${ex.deals.size} deal(s); queued for LLM if enabled"))
    }

    // ---------- senders ----------
    get("/senders") {
        val user = call.requireUser(app)
        call.respond(app.senders.listWithStats(user.id).map { it.dto() })
    }
    patch("/senders/{id}") {
        val user = call.requireUser(app)
        val id = call.idParam()
        val b = call.receive<SenderPatchDto>()
        if (app.senders.update(id, user.id, b.engagementEnabled, b.muted) == 0) notFound()
        if (b.engagementEnabled == false) app.engagement.skipPendingForSender(user.id, id)
        call.respond(OkDto())
    }

    // ---------- accounts ----------
    get("/accounts") {
        val user = call.requireUser(app)
        call.respond(app.accounts.list(user.id).map { it.dto() })
    }
    post("/accounts") {
        val user = call.requireUser(app)
        val b = call.receive<AccountInputDto>()
        val pw = b.imapPassword?.takeIf { it.isNotEmpty() } ?: bad("IMAP password is required")
        val id = app.accounts.create(toAccount(app, b, user.id, existing = null, imapPassword = pw))
        call.respond(app.accounts.byId(id)!!.dto())
    }
    put("/accounts/{id}") {
        val user = call.requireUser(app)
        val existing = app.accounts.byIdForUser(call.idParam(), user.id) ?: notFound()
        val b = call.receive<AccountInputDto>()
        app.accounts.update(toAccount(app, b, user.id, existing, b.imapPassword?.takeIf { it.isNotEmpty() }))
        call.respond(app.accounts.byId(existing.id)!!.dto())
    }
    delete("/accounts/{id}") {
        val user = call.requireUser(app)
        if (app.accounts.delete(call.idParam(), user.id) == 0) notFound()
        call.respond(OkDto())
    }
    post("/accounts/test") {
        val user = call.requireUser(app)
        val b = call.receive<AccountInputDto>()
        val existing = b.id?.let { app.accounts.byIdForUser(it, user.id) }
        if (existing != null && existing.isOAuth) {
            val r = withContext(Dispatchers.IO) { testOAuthAccount(app, existing) }
            call.respond(r)
            return@post
        }
        val imapPw = b.imapPassword?.takeIf { it.isNotEmpty() } ?: existing?.let { app.secrets.decrypt(it.imapPasswordEnc) } ?: bad("IMAP password is required")
        val result = withContext(Dispatchers.IO) {
            var imapErr: String? = null
            var folders = emptyList<String>()
            var spam: String? = null
            runCatching {
                Imap.connect(ImapSettings(b.imapHost.trim(), b.imapPort, Security.of(b.imapSecurity), b.imapUsername.trim(), imapPw)).use { store ->
                    folders = Imap.listFolders(store)
                    spam = Imap.findSpamFolder(store, b.spamFolder)?.fullName
                }
            }.onFailure { imapErr = it.message ?: it::class.simpleName }
            var smtpOk: Boolean? = null
            var smtpErr: String? = null
            if (!b.smtpHost.isNullOrBlank() && b.smtpPort != null) {
                val smtpPw = b.smtpPassword?.takeIf { it.isNotEmpty() } ?: existing?.smtpPasswordEnc?.let { app.secrets.decrypt(it) } ?: imapPw
                runCatching {
                    Smtp.test(SmtpSettings(b.smtpHost.trim(), b.smtpPort, Security.of(b.smtpSecurity ?: "starttls"), b.smtpUsername?.ifBlank { null } ?: b.imapUsername, smtpPw, b.smtpFrom ?: b.imapUsername))
                }.onSuccess { smtpOk = true }.onFailure { smtpOk = false; smtpErr = it.message ?: it::class.simpleName }
            }
            AccountTestDto(imapErr == null, imapErr, folders, spam, smtpOk, smtpErr)
        }
        call.respond(result)
    }
    post("/accounts/{id}/poll") {
        val user = call.requireUser(app)
        val account = app.accounts.byIdForUser(call.idParam(), user.id) ?: notFound()
        val r = try { app.pollAccount(account.id) } catch (e: Exception) { throw ApiError(HttpStatusCode.BadGateway, "Mailbox error: ${e.message}") } ?: notFound()
        call.respond(PollResultDto(r.fetched, r.newEmails, r.newDeals, r.rescued, r.markedRead))
    }

    // ---------- round-up ----------
    get("/roundup") {
        val user = call.requireUser(app)
        val s = app.roundups.get(user.id)
        call.respond(RoundupPageDto(s.dto(Schedule.describe(s)), app.roundups.recentLog(user.id).map { RoundupLogDto(it.sentAt.toString(), it.dealCount, it.status, it.error) }))
    }
    put("/roundup") {
        val user = call.requireUser(app)
        val b = call.receive<RoundupDto>()
        if (b.frequency !in setOf("hours", "daily", "weekly", "monthly", "custom")) bad("Invalid frequency")
        val customDays = b.customDays.filter { it in 1..7 }.distinct()
        val customTimes = b.customTimes.map { t ->
            runCatching { java.time.LocalTime.parse(t.trim()).withSecond(0).withNano(0) }.getOrElse { bad("Invalid time: $t (use HH:MM)") }
        }.distinct()
        if (b.frequency == "custom") {
            if (customDays.isEmpty()) bad("Pick at least one day")
            if (customTimes.isEmpty()) bad("Add at least one time")
            if (customTimes.size > 24) bad("Use at most 24 times a day")
        }
        if (b.toAddress.isNotBlank() && !EMAIL_RE.matches(b.toAddress.trim())) bad("Invalid destination address")
        if (b.sendAccountId != null && app.accounts.byIdForUser(b.sendAccountId, user.id) == null) bad("Unknown send account")
        val s = RoundupSettings(
            userId = user.id, enabled = b.enabled, frequency = b.frequency, intervalHours = b.intervalHours.coerceIn(1, 168),
            hourOfDay = b.hourOfDay.coerceIn(0, 23), dayOfWeek = b.dayOfWeek.coerceIn(1, 7), dayOfMonth = b.dayOfMonth.coerceIn(1, 28),
            toAddress = b.toAddress.trim(), sendAccountId = b.sendAccountId, exclusiveOnly = b.exclusiveOnly,
            minConfidence = b.minConfidence.coerceIn(0.0, 1.0), includeExpiring = b.includeExpiring, sendEmpty = b.sendEmpty,
            customDays = customDays.ifEmpty { listOf(1, 2, 3, 4, 5) },
            customTimes = customTimes.ifEmpty { listOf(java.time.LocalTime.of(7, 0)) },
            includeOzbargain = b.includeOzbargain,
        )
        val withNext = s.copy(nextRunAt = if (s.enabled) Schedule.next(s, Instant.now(), user.zone) else null)
        app.roundups.save(withNext)
        val saved = app.roundups.get(user.id)
        call.respond(saved.dto(Schedule.describe(saved)))
    }
    get("/roundup/preview") {
        val user = call.requireUser(app)
        val (r, n) = app.roundup.preview(user, app.roundups.get(user.id))
        call.respond(RoundupPreviewDto(r.subject, r.html, n))
    }
    post("/roundup/send") {
        val user = call.requireUser(app)
        val msg = try {
            withContext(Dispatchers.IO) { app.roundup.sendNow(user, app.roundups.get(user.id)) }
        } catch (e: IllegalStateException) { bad(e.message ?: "Cannot send") } catch (e: Exception) {
            throw ApiError(HttpStatusCode.BadGateway, "Sending failed: ${e.message}")
        }
        call.respond(OkDto(message = msg))
    }

    // ---------- OzBargain ----------
    fun watchInput(b: OzbWatchDto): com.discounteer.ozb.OzbRepo.WatchInput {
        val name = b.name.trim().take(80).ifEmpty { bad("Give the watch a name") }
        fun clean(s: String) = com.discounteer.ozb.OzbWatch.terms(s).joinToString("\n") { it.take(100) }.take(4000)
        val w = com.discounteer.ozb.OzbRepo.WatchInput(name, clean(b.keywords), clean(b.sites), clean(b.tags), clean(b.exclude), b.minVotes.coerceIn(-50, 5000), b.inRoundup, b.enabled)
        if (w.keywords.isEmpty() && w.sites.isEmpty() && w.tags.isEmpty()) bad("Add at least one keyword, website or OzBargain tag")
        return w
    }
    fun asWatch(id: Long, userId: Long, w: com.discounteer.ozb.OzbRepo.WatchInput) = com.discounteer.ozb.OzbWatch(
        id, userId, w.name, com.discounteer.ozb.OzbWatch.terms(w.keywords), com.discounteer.ozb.OzbWatch.terms(w.sites),
        com.discounteer.ozb.OzbWatch.terms(w.tags), com.discounteer.ozb.OzbWatch.terms(w.exclude), w.minVotes, w.inRoundup, w.enabled,
    )
    get("/ozb/watches") {
        val user = call.requireUser(app)
        val counts = app.ozbRepo.matchCounts(user.id)
        call.respond(app.ozbRepo.watches(user.id).map { it.dto(counts[it.id] ?: 0) })
    }
    post("/ozb/watches") {
        val user = call.requireUser(app)
        val w = watchInput(call.receive<OzbWatchDto>())
        val id = app.ozbRepo.createWatch(user.id, w)
        val n = app.ozb.rematch(asWatch(id, user.id, w))
        if (w.tags.isNotEmpty() && w.enabled) app.background("OzBargain history") { app.ozb.history(asWatch(id, user.id, w)) }
        call.respond(app.ozbRepo.watch(id, user.id)!!.dto(n))
    }
    put("/ozb/watches/{id}") {
        val user = call.requireUser(app)
        val id = call.idParam()
        app.ozbRepo.watch(id, user.id) ?: notFound()
        val w = watchInput(call.receive<OzbWatchDto>())
        app.ozbRepo.updateWatch(id, user.id, w)
        val n = app.ozb.rematch(asWatch(id, user.id, w))
        if (w.tags.isNotEmpty() && w.enabled) app.background("OzBargain history") { app.ozb.history(asWatch(id, user.id, w)) }
        call.respond(app.ozbRepo.watch(id, user.id)!!.dto(n))
    }
    delete("/ozb/watches/{id}") {
        val user = call.requireUser(app)
        if (app.ozbRepo.deleteWatch(call.idParam(), user.id) == 0) notFound()
        call.respond(OkDto())
    }
    post("/ozb/watches/{id}/history") {
        val user = call.requireUser(app)
        val w = app.ozbRepo.watch(call.idParam(), user.id) ?: notFound()
        if (w.tags.isEmpty()) bad("Add an OzBargain brand, product or tag to this watch to look back through its history")
        val r = withContext(Dispatchers.IO) { app.ozb.history(w) }
        call.respond(OzbHistoryDto(r.feedsChecked, r.itemsFound, r.newMatches, r.feeds, r.unresolved))
    }
    post("/ozb/preview") {
        val user = call.requireUser(app)
        val w = watchInput(call.receive<OzbWatchDto>())
        call.respond(app.ozb.preview(asWatch(0, user.id, w)).map { it.dto() })
    }
    get("/ozb/matches") {
        val user = call.requireUser(app)
        val (rows, total) = app.ozbRepo.matches(
            user.id, call.q("watch")?.toLongOrNull(), call.q("status") ?: "active", call.q("expired") == "include",
            call.q("limit")?.toIntOrNull()?.coerceIn(1, 200) ?: 60, call.q("offset")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        )
        call.respond(PageDto(rows.map { OzbMatchDto(it.item.dto(), it.watchId, it.watchName, it.matchedAt.toString(), it.status) }, total))
    }
    patch("/ozb/matches/{watchId}/{itemId}") {
        val user = call.requireUser(app)
        val b = call.receive<OzbMatchStatusDto>()
        if (b.status !in setOf("active", "dismissed")) bad("Invalid status")
        if (app.ozbRepo.setMatchStatus(user.id, call.idParam("watchId"), call.idParam("itemId"), b.status) == 0) notFound()
        call.respond(OkDto())
    }
    get("/ozb/status") {
        call.requireUser(app)
        val s = app.ozb.status()
        call.respond(OzbStatusDto(s.lastFetchAt?.toString(), s.lastError, app.ozbRepo.itemCount(), app.ozb.feeds(), app.ozb.intervalMinutes()))
    }
    post("/ozb/refresh") {
        call.requireUser(app)
        // Shared by everyone, so at most once a minute however often people press the button.
        val last = app.ozb.status().lastFetchAt
        if (last == null || last.isBefore(Instant.now().minusSeconds(60))) withContext(Dispatchers.IO) { app.ozb.refresh() }
        val s = app.ozb.status()
        call.respond(OzbStatusDto(s.lastFetchAt?.toString(), s.lastError, app.ozbRepo.itemCount(), app.ozb.feeds(), app.ozb.intervalMinutes()))
    }

    // ---------- OAuth mailbox sign-in ----------
    get("/oauth/providers") {
        call.requireUser(app)
        call.respond(com.discounteer.mail.OAuthProvider.ALL.map { OAuthProviderDto(it.id, it.name, app.settings.oauthClient(it.id).configured) })
    }
    post("/oauth/{provider}/start") {
        val user = call.requireUser(app)
        val provider = com.discounteer.mail.OAuthProvider.byId(call.parameters["provider"] ?: "") ?: notFound()
        val b = call.receive<OAuthStartDto>()
        if (b.accountId != null) app.accounts.byIdForUser(b.accountId, user.id) ?: notFound()
        val url = try {
            app.oauth.authorizationUrl(provider, user.id, b.accountId)
        } catch (e: com.discounteer.mail.OAuthException) { bad(e.message ?: "OAuth error") }
        call.respond(OAuthUrlDto(url))
    }
    // The provider redirects the browser here. The session cookie (SameSite=Lax) is sent on this top-level navigation.
    get("/oauth/{provider}/callback") {
        val user = call.sessionUser(app)
        if (user == null) { call.respondRedirect("/login"); return@get }
        val p = call.request.queryParameters
        val target = try {
            val r = withContext(Dispatchers.IO) {
                app.oauth.handleCallback(call.parameters["provider"] ?: "", user.id, p["state"], p["code"], p["error"], p["error_description"])
            }
            "/mailboxes?connected=" + java.net.URLEncoder.encode(r.email, Charsets.UTF_8)
        } catch (e: com.discounteer.mail.OAuthException) {
            "/mailboxes?oauthError=" + java.net.URLEncoder.encode(e.message ?: "Sign-in failed", Charsets.UTF_8)
        }
        call.respondRedirect(target)
    }

    // ---------- admin ----------
    get("/admin/users") { call.requireAdmin(app); call.respond(app.users.list().map { it.dto() }) }
    post("/admin/users") {
        call.requireAdmin(app)
        val b = call.receive<AdminUserInputDto>()
        if (!EMAIL_RE.matches(b.email.trim())) bad("Enter a valid email address")
        validPassword(b.password)
        if (app.users.byEmail(b.email) != null) bad("An account with that email already exists")
        call.respond(app.users.create(b.email, Passwords.hash(b.password), b.displayName, b.isAdmin, "UTC").dto())
    }
    patch("/admin/users/{id}") {
        val me = call.requireAdmin(app)
        val id = call.idParam()
        val b = call.receive<AdminUserPatchDto>()
        if (!b.isAdmin && id == me.id && app.users.adminCount() <= 1) bad("You are the last admin")
        app.users.setAdmin(id, b.isAdmin)
        call.respond(OkDto())
    }
    delete("/admin/users/{id}") {
        val me = call.requireAdmin(app)
        val id = call.idParam()
        if (id == me.id) bad("You cannot delete yourself")
        app.users.delete(id)
        call.respond(OkDto())
    }
    get("/admin/settings") {
        call.requireAdmin(app)
        call.respond(adminSettings(app))
    }
    put("/admin/settings") {
        call.requireAdmin(app)
        val b = call.receive<AdminSettingsDto>()
        app.ozb.saveConfig(b.ozbargain.feeds, b.ozbargain.intervalMinutes) // validates first, so a bad URL saves nothing
        app.ozb.saveOptions(b.ozbargain.alwaysCollect, b.ozbargain.retentionDays)
        app.settings.setRegistrationOpen(b.registrationOpen)
        app.settings.saveJev(
            com.discounteer.extract.JevConfig(b.jev.enabled, b.jev.baseUrl, b.jev.model, "", b.jev.backfillDays, b.jev.threshold),
            b.jev.apiKey,
        )
        for (o in b.oauth) {
            if (com.discounteer.mail.OAuthProvider.byId(o.provider) != null) app.settings.saveOAuthClient(o.provider, o.clientId, o.clientSecret, o.tenant)
        }
        app.settings.saveLlm(
            LlmConfig(b.llm.enabled, b.llm.baseUrl, b.llm.model, "", b.llm.backfillDays, b.llm.timeoutSeconds, b.llm.maxChars),
            b.llm.apiKey,
        )
        call.respond(adminSettings(app))
    }
    post("/admin/jev/test") {
        call.requireAdmin(app)
        val b = call.receive<JevSettingsDto>()
        val cfg = com.discounteer.extract.JevConfig(true, b.baseUrl, b.model, b.apiKey ?: app.settings.jev().apiKey)
        val r = withContext(Dispatchers.IO) {
            val client = com.discounteer.extract.JevClient(cfg)
            if (!client.healthy()) return@withContext JevTestDto(false, "No response from ${cfg.baseUrl}/health. Is jev running with --host 0.0.0.0?")
            runCatching {
                client.yesNo(
                    "Subject: Welcome!\n\nThanks for joining our list. Here's 15% off with your exclusive subscriber code WELCOME15.",
                    mapOf("t" to "Is this offer only available to people on this mailing list?"),
                )["t"]
            }.fold({ JevTestDto(true, sample = it) }, { JevTestDto(false, it.message) })
        }
        call.respond(r)
    }
    post("/admin/llm/test") {
        call.requireAdmin(app)
        val b = call.receive<LlmSettingsDto>()
        val key = b.apiKey ?: app.settings.llm().apiKey
        val r = withContext(Dispatchers.IO) {
            runCatching { LlmClient(LlmConfig(true, b.baseUrl, b.model, key)).listModels() }
                .fold({ LlmTestDto(true, it) }, { LlmTestDto(false, error = it.message) })
        }
        call.respond(r)
    }
}

private fun testOAuthAccount(app: App, a: MailAccount): AccountTestDto {
    var imapErr: String? = null
    var folders = emptyList<String>()
    var spam: String? = null
    runCatching {
        Imap.connect(app.mailAuth.imap(a)).use { store ->
            folders = Imap.listFolders(store)
            spam = Imap.findSpamFolder(store, a.spamFolder)?.fullName
        }
    }.onFailure { imapErr = it.message ?: it::class.simpleName }
    var smtpOk: Boolean? = null
    var smtpErr: String? = null
    runCatching { app.mailAuth.smtp(a)?.let { Smtp.test(it) } }
        .onSuccess { smtpOk = true }.onFailure { smtpOk = false; smtpErr = it.message ?: it::class.simpleName }
    return AccountTestDto(imapErr == null, imapErr, folders, spam, smtpOk, smtpErr)
}

private fun adminSettings(app: App): AdminSettingsDto {
    val c = app.settings.llm()
    val s = app.llm.status()
    return AdminSettingsDto(
        app.settings.registrationOpen(),
        LlmSettingsDto(c.enabled, c.baseUrl, c.model, c.apiKey.isNotEmpty(), null, c.backfillDays, c.timeoutSeconds, c.maxChars),
        LlmStatusDto(s.enabled, s.available, s.lastCheckAt?.toString(), s.lastError, s.processedTotal, s.lastProcessedAt?.toString(), s.pending),
        com.discounteer.mail.OAuthProvider.ALL.map { p ->
            val client = app.settings.oauthClient(p.id)
            OAuthClientDto(p.id, p.name, client.clientId, client.clientSecret.isNotEmpty(), null, app.oauth.redirectUri(p), client.tenant)
        },
        app.settings.jev().let { j -> JevSettingsDto(j.enabled, j.baseUrl, j.model, j.apiKey.isNotEmpty(), null, j.backfillDays, j.threshold) },
        app.jev.status().let { j -> JevStatusDto(j.enabled, j.available, j.lastCheckAt?.toString(), j.lastError, j.checkedTotal, j.pending) },
        OzbSettingsDto(app.ozb.feeds(), app.ozb.intervalMinutes(), app.ozb.alwaysCollect(), app.ozb.retentionDays()),
    )
}

private fun toAccount(app: App, b: AccountInputDto, userId: Long, existing: MailAccount?, imapPassword: String?): MailAccount {
    // OAuth mailboxes get their server settings and tokens from the sign-in; only local preferences are editable.
    if (existing != null && existing.isOAuth) {
        return existing.copy(
            label = b.label.trim().take(80), inboxFolder = b.inboxFolder.trim().ifBlank { "INBOX" },
            spamFolder = b.spamFolder?.trim()?.ifBlank { null }, smtpFrom = b.smtpFrom?.trim()?.ifBlank { null },
            enabled = b.enabled, initialSyncDays = b.initialSyncDays.coerceIn(0, 365),
        )
    }
    if (b.imapHost.isBlank() || b.imapUsername.isBlank()) bad("IMAP host and username are required")
    if (b.imapPort !in 1..65535) bad("Invalid IMAP port")
    val smtpHost = b.smtpHost?.trim()?.ifBlank { null }
    if (smtpHost != null && (b.smtpPort == null || b.smtpPort !in 1..65535)) bad("Invalid SMTP port")
    val imapEnc = imapPassword?.let { app.secrets.encrypt(it) } ?: existing?.imapPasswordEnc ?: bad("IMAP password is required")
    val smtpEnc = when {
        smtpHost == null -> null
        !b.smtpPassword.isNullOrEmpty() -> app.secrets.encrypt(b.smtpPassword)
        else -> existing?.smtpPasswordEnc // null = reuse the IMAP password
    }
    return MailAccount(
        id = existing?.id ?: 0, userId = userId, label = b.label.trim().take(80), imapHost = b.imapHost.trim(), imapPort = b.imapPort,
        imapSecurity = Security.of(b.imapSecurity), imapUsername = b.imapUsername.trim(), imapPasswordEnc = imapEnc,
        inboxFolder = b.inboxFolder.trim().ifBlank { "INBOX" }, spamFolder = b.spamFolder?.trim()?.ifBlank { null },
        smtpHost = smtpHost, smtpPort = if (smtpHost != null) b.smtpPort else null,
        smtpSecurity = if (smtpHost != null) Security.of(b.smtpSecurity ?: "starttls") else null,
        smtpUsername = b.smtpUsername?.trim()?.ifBlank { null }, smtpPasswordEnc = smtpEnc, smtpFrom = b.smtpFrom?.trim()?.ifBlank { null },
        enabled = b.enabled, initialSyncDays = b.initialSyncDays.coerceIn(0, 365), lastPolledAt = existing?.lastPolledAt, lastError = existing?.lastError,
    )
}
