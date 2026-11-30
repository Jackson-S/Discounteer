package com.discounteer.service

import com.discounteer.Config
import com.discounteer.extract.HeuristicExtractor
import com.discounteer.extract.LlmClient
import com.discounteer.extract.LlmConfig
import com.discounteer.extract.LlmException
import com.discounteer.extract.LlmExtractor
import com.discounteer.mail.OutgoingMail
import com.discounteer.mail.Smtp
import com.discounteer.mail.SmtpSettings
import com.discounteer.repo.AccountRepo
import com.discounteer.repo.DealRepo
import com.discounteer.repo.EmailRepo
import com.discounteer.repo.MailAccount
import com.discounteer.repo.RoundupRepo
import com.discounteer.repo.RoundupSettings
import com.discounteer.repo.Security
import com.discounteer.repo.SettingsRepo
import com.discounteer.repo.User
import com.discounteer.repo.UserRepo
import com.discounteer.roundup.RoundupRenderer
import com.discounteer.roundup.Schedule
import com.discounteer.security.SecretBox
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/** Global settings stored in app_settings. */
class AppSettings(private val repo: SettingsRepo, private val secrets: SecretBox, private val defaultJevUrl: String = "http://host.docker.internal:8017") {
    fun registrationOpen(): Boolean = repo.get("registration_open")?.toBoolean() ?: false
    fun setRegistrationOpen(v: Boolean) = repo.set("registration_open", v.toString())

    fun llm(): LlmConfig {
        val all = repo.all()
        return LlmConfig(
            enabled = all["llm_enabled"]?.toBoolean() ?: false,
            baseUrl = all["llm_base_url"] ?: "",
            model = all["llm_model"] ?: "",
            apiKey = all["llm_api_key"]?.let { runCatching { secrets.decrypt(java.util.Base64.getDecoder().decode(it)) }.getOrNull() } ?: "",
            backfillDays = all["llm_backfill_days"]?.toIntOrNull() ?: 30,
            timeoutSeconds = all["llm_timeout_seconds"]?.toIntOrNull() ?: 120,
            maxChars = all["llm_max_chars"]?.toIntOrNull() ?: 8000,
        )
    }

    fun jev(): com.discounteer.extract.JevConfig {
        val all = repo.all()
        val d = com.discounteer.extract.JevConfig()
        return com.discounteer.extract.JevConfig(
            enabled = all["jev_enabled"]?.toBoolean() ?: false,
            baseUrl = all["jev_base_url"]?.ifBlank { null } ?: defaultJevUrl,
            model = all["jev_model"]?.ifBlank { null } ?: d.model,
            apiKey = all["jev_api_key"]?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { secrets.decrypt(java.util.Base64.getDecoder().decode(it)) }.getOrNull() } ?: "",
            backfillDays = all["jev_backfill_days"]?.toIntOrNull() ?: d.backfillDays,
            threshold = all["jev_threshold"]?.toDoubleOrNull() ?: d.threshold,
        )
    }

    /** [apiKey] null keeps the existing key; empty string clears it. */
    fun saveJev(c: com.discounteer.extract.JevConfig, apiKey: String?) {
        repo.set("jev_enabled", c.enabled.toString())
        repo.set("jev_base_url", c.baseUrl.trim())
        repo.set("jev_model", c.model.trim())
        repo.set("jev_backfill_days", c.backfillDays.coerceIn(1, 365).toString())
        repo.set("jev_threshold", c.threshold.coerceIn(0.05, 0.95).toString())
        if (apiKey != null) repo.set("jev_api_key", if (apiKey.isEmpty()) "" else java.util.Base64.getEncoder().encodeToString(secrets.encrypt(apiKey)))
    }

    fun oauthClient(provider: String): com.discounteer.mail.OAuthClient {
        val all = repo.all()
        return com.discounteer.mail.OAuthClient(
            clientId = all["oauth_${provider}_client_id"] ?: "",
            clientSecret = all["oauth_${provider}_client_secret"]?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { secrets.decrypt(java.util.Base64.getDecoder().decode(it)) }.getOrNull() } ?: "",
            tenant = all["oauth_${provider}_tenant"]?.ifBlank { null } ?: "common",
        )
    }

    /** [secret] null keeps the existing one; empty string clears it. [tenant] null keeps the existing one. */
    fun saveOAuthClient(provider: String, clientId: String, secret: String?, tenant: String? = null) {
        repo.set("oauth_${provider}_client_id", clientId.trim())
        if (tenant != null) {
            val t = tenant.trim().ifBlank { "common" }
            require(Regex("^(common|consumers|organizations|[0-9a-fA-F-]{36}|[A-Za-z0-9.-]+\\.[A-Za-z]{2,})$").matches(t)) { "Accounts allowed must be common, consumers, organizations, or a tenant ID/domain" }
            repo.set("oauth_${provider}_tenant", t)
        }
        if (secret != null) {
            val t = secret.trim()
            // Entra shows a GUID "Secret ID" next to the real secret; it's an easy thing to paste by mistake.
            require(!(provider == "microsoft" && Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$").matches(t))) {
                "That looks like the Secret ID. Paste the secret's Value instead (shown only once, right after you create the secret)."
            }
            require(!t.contains("****")) { "That's the masked value. Create a new client secret and copy its Value straight away." }
            repo.set("oauth_${provider}_client_secret", if (secret.isEmpty()) "" else java.util.Base64.getEncoder().encodeToString(secrets.encrypt(secret.trim())))
        }
    }

    /** [apiKey] null keeps the existing key; empty string clears it. */
    fun saveLlm(c: LlmConfig, apiKey: String?) {
        repo.set("llm_enabled", c.enabled.toString())
        repo.set("llm_base_url", c.baseUrl.trim())
        repo.set("llm_model", c.model.trim())
        repo.set("llm_backfill_days", c.backfillDays.coerceIn(1, 365).toString())
        repo.set("llm_timeout_seconds", c.timeoutSeconds.coerceIn(10, 900).toString())
        repo.set("llm_max_chars", c.maxChars.coerceIn(1000, 60000).toString())
        if (apiKey != null) repo.set("llm_api_key", if (apiKey.isEmpty()) "" else java.util.Base64.getEncoder().encodeToString(secrets.encrypt(apiKey)))
    }
}

/**
 * Optional LLM pass. The model may only be switched on now and then (e.g. a desktop running Ollama),
 * so this checks availability before each batch and backfills every email the LLM has not seen yet,
 * newest first, within the backfill window.
 */
class LlmService(
    private val settings: AppSettings,
    private val emails: EmailRepo,
    private val users: UserRepo,
    private val dealService: DealService,
    private val clientFactory: (LlmConfig) -> LlmClient = { LlmClient(it) },
) {
    private val log = LoggerFactory.getLogger(LlmService::class.java)

    data class Status(
        val enabled: Boolean = false,
        val available: Boolean = false,
        val lastCheckAt: Instant? = null,
        val lastError: String? = null,
        val processedTotal: Long = 0,
        val lastProcessedAt: Instant? = null,
        val pending: Int = 0,
    )

    private val status = AtomicReference(Status())
    fun status(): Status = status.get().copy(pending = runCatching { emails.countLlmPending(settings.llm().backfillDays) }.getOrDefault(0))

    /** Processes up to [maxEmails]; returns the number processed (0 when disabled/unavailable/nothing to do). */
    fun runBatch(maxEmails: Int = 20): Int {
        val cfg = settings.llm()
        if (!cfg.enabled || cfg.baseUrl.isBlank() || cfg.model.isBlank()) {
            status.updateAndGet { it.copy(enabled = false, available = false) }
            return 0
        }
        val pending = emails.llmPending(cfg.backfillDays, maxEmails)
        if (pending.isEmpty()) { status.updateAndGet { it.copy(enabled = true) }; return 0 }
        val client = clientFactory(cfg)
        try {
            client.listModels()
            status.updateAndGet { it.copy(enabled = true, available = true, lastCheckAt = Instant.now(), lastError = null) }
        } catch (e: LlmException) {
            status.updateAndGet { it.copy(enabled = true, available = false, lastCheckAt = Instant.now(), lastError = e.message) }
            return 0
        }
        var done = 0
        var jsonMode = true
        val userCache = HashMap<Long, User?>()
        for (email in pending) {
            val user = userCache.getOrPut(email.userId) { users.byId(email.userId) } ?: continue
            val input = email.toInput(user)
            val content = HeuristicExtractor.extract(input).content
            val prompt = LlmExtractor.buildPrompt(input, content, cfg.maxChars)
            try {
                val raw = try {
                    client.chat(LlmExtractor.SYSTEM_PROMPT, prompt.user, jsonMode)
                } catch (e: LlmException) {
                    // Some servers reject response_format; retry once without it and remember.
                    if (jsonMode && e.status == 400) { jsonMode = false; client.chat(LlmExtractor.SYSTEM_PROMPT, prompt.user, false) } else throw e
                }
                val result = LlmExtractor.parse(raw, prompt, input, content)
                dealService.applyLlm(email, result)
                done++
                status.updateAndGet { it.copy(processedTotal = it.processedTotal + 1, lastProcessedAt = Instant.now()) }
            } catch (e: LlmException) {
                if (e.status == null && e.message?.contains("unreachable") == true) {
                    // Endpoint went away mid-batch: stop without penalising this email.
                    status.updateAndGet { it.copy(available = false, lastError = e.message) }
                    break
                }
                log.warn("LLM failed for email {}: {}", email.id, e.message)
                emails.markLlmFailed(email.id, e.message ?: "LLM error")
            } catch (e: Exception) {
                log.warn("LLM processing crashed for email {}: {}", email.id, e.toString())
                emails.markLlmFailed(email.id, e.toString())
            }
        }
        return done
    }
}

class RoundupService(
    private val config: Config,
    private val roundups: RoundupRepo,
    private val deals: DealRepo,
    private val users: UserRepo,
    private val accounts: AccountRepo,
    private val auth: com.discounteer.mail.MailAuth,
    private val ozb: com.discounteer.ozb.OzbRepo? = null,
    private val sender: (SmtpSettings, OutgoingMail) -> Unit = Smtp::send,
) {
    private val log = LoggerFactory.getLogger(RoundupService::class.java)

    fun smtpSettings(a: MailAccount): SmtpSettings? = auth.smtp(a)

    fun preview(user: User, s: RoundupSettings, now: Instant = Instant.now()): Pair<RoundupRenderer.Rendered, Int> {
        val next = Schedule.next(s, now, user.zone)
        val newDeals = deals.forRoundup(user.id, s.exclusiveOnly, s.minConfidence)
        val expiring = if (s.includeExpiring) deals.expiringBefore(user.id, next, s.exclusiveOnly) else emptyList()
        val ozbMatches = if (s.includeOzbargain) ozb?.forRoundup(user.id).orEmpty() else emptyList()
        return RoundupRenderer.render(newDeals, expiring, user.zone, config.publicUrl, now, Schedule.describe(s), ozbMatches) to newDeals.size + ozbMatches.size
    }

    /** Sends a round-up now. Returns a human readable outcome. */
    fun sendNow(user: User, s: RoundupSettings, now: Instant = Instant.now(), scheduled: Boolean = false): String {
        val next = Schedule.next(s, now, user.zone)
        val newDeals = deals.forRoundup(user.id, s.exclusiveOnly, s.minConfidence)
        val expiring = if (s.includeExpiring) deals.expiringBefore(user.id, next, s.exclusiveOnly) else emptyList()
        val ozbMatches = if (s.includeOzbargain) ozb?.forRoundup(user.id).orEmpty() else emptyList()
        if (newDeals.isEmpty() && expiring.isEmpty() && ozbMatches.isEmpty() && !s.sendEmpty && scheduled) {
            roundups.markRun(user.id, false, next)
            roundups.log(user.id, 0, "skipped", "nothing new")
            return "Nothing new to send"
        }
        val account = (s.sendAccountId?.let { accounts.byIdForUser(it, user.id) } ?: accounts.list(user.id).firstOrNull { it.hasSmtp })
        val smtp = try {
            account?.let { smtpSettings(it) }
        } catch (e: com.discounteer.mail.OAuthException) {
            roundups.log(user.id, newDeals.size, "failed", e.message)
            if (scheduled) roundups.markRun(user.id, false, next)
            throw IllegalStateException(e.message)
        }
        val to = s.toAddress.ifBlank { user.email }
        if (smtp == null) {
            roundups.log(user.id, newDeals.size, "failed", "No mail account with SMTP settings")
            if (scheduled) roundups.markRun(user.id, false, next)
            throw IllegalStateException("No mail account with SMTP settings to send from")
        }
        val rendered = RoundupRenderer.render(newDeals, expiring, user.zone, config.publicUrl, now, Schedule.describe(s), ozbMatches)
        try {
            sender(smtp, OutgoingMail(to, rendered.subject, rendered.html, rendered.text))
        } catch (e: Exception) {
            log.warn("Round-up for user {} failed: {}", user.id, e.toString())
            roundups.log(user.id, newDeals.size, "failed", e.message)
            if (scheduled) roundups.markRun(user.id, false, next)
            throw e
        }
        deals.markRoundupSent(newDeals.map { it.id })
        ozb?.markRoundupSent(user.id, ozbMatches.map { it.item.id })
        roundups.markRun(user.id, true, if (scheduled || s.enabled) next else null)
        roundups.log(user.id, newDeals.size, "sent", null)
        return "Sent ${newDeals.size} deal(s)" + (if (ozbMatches.isNotEmpty()) " and ${ozbMatches.size} OzBargain match(es)" else "") + " to $to"
    }

    fun runDue(now: Instant = Instant.now()): Int {
        var n = 0
        for (s in roundups.due(10)) {
            val user = users.byId(s.userId) ?: continue
            runCatching { sendNow(user, s, now, scheduled = true) }.onFailure { log.warn("Scheduled round-up failed for {}: {}", user.id, it.message) }
            n++
        }
        return n
    }
}

/**
 * Optional jev pass (github.com/feder-cr/jev): a fast CPU decision model that judges, per deal, whether the
 * offer is subscriber-only and whether it's actually redeemable. Runs on new deals and backfills older ones
 * whenever jev is reachable; deals rewritten by the LLM are re-checked.
 */
class JevService(
    private val settings: AppSettings,
    private val deals: DealRepo,
    private val emails: EmailRepo,
    private val clientFactory: (com.discounteer.extract.JevConfig) -> com.discounteer.extract.JevClient = { com.discounteer.extract.JevClient(it) },
) {
    private val log = LoggerFactory.getLogger(JevService::class.java)

    data class Status(
        val enabled: Boolean = false,
        val available: Boolean = false,
        val lastCheckAt: Instant? = null,
        val lastError: String? = null,
        val checkedTotal: Long = 0,
        val pending: Int = 0,
    )

    private val status = AtomicReference(Status())
    fun status(): Status = status.get().copy(pending = runCatching { deals.countJevPending(settings.jev().backfillDays) }.getOrDefault(0))

    /** Judges the deals of up to [maxEmails] emails; returns the number of deals updated. */
    fun runBatch(maxEmails: Int = 50): Int {
        val cfg = settings.jev()
        if (!cfg.enabled || cfg.baseUrl.isBlank()) {
            status.updateAndGet { it.copy(enabled = false, available = false) }
            return 0
        }
        val emailIds = deals.jevPendingEmails(cfg.backfillDays, maxEmails)
        if (emailIds.isEmpty()) { status.updateAndGet { it.copy(enabled = true) }; return 0 }
        val client = clientFactory(cfg)
        val up = client.healthy()
        status.updateAndGet { it.copy(enabled = true, available = up, lastCheckAt = Instant.now(), lastError = if (up) null else "Not reachable at ${cfg.baseUrl}") }
        if (!up) return 0

        var updated = 0
        for (emailId in emailIds) {
            val email = emails.byId(emailId) ?: continue
            val pending = deals.forEmail(emailId).filter { it.jevAt == null && it.status == "active" }
            if (pending.isEmpty()) continue
            val questions = pending.flatMap { d -> com.discounteer.extract.JevClient.questionsFor(d.id, d.title, d.code).entries }.associate { it.key to it.value }
            val answers = try {
                client.yesNo(stateFor(email, pending), questions)
            } catch (e: com.discounteer.extract.JevException) {
                if (e.unreachable) {
                    status.updateAndGet { it.copy(available = false, lastError = e.message) }
                    break
                }
                log.warn("jev failed for email {}: {}", emailId, e.message)
                deals.markJevFailed(pending.map { it.id })
                continue
            }
            for (d in pending) {
                val px = answers["${d.id}_x"]
                val pr = answers["${d.id}_r"]
                if (px == null || pr == null) { deals.markJevFailed(listOf(d.id)); continue }
                val pct = (px * 100).roundToInt()
                val oldReason = d.exclusivityReason.split("; ").filterNot { it.startsWith("jev:") }.joinToString("; ")
                val reason = listOf("jev: $pct% likely subscriber-only", oldReason).filter { it.isNotBlank() }.joinToString("; ")
                // Unredeemable-looking offers lose confidence (and drop out of round-ups); clear ones barely change.
                val confidence = (d.confidence * (0.4 + 0.6 * pr)).coerceIn(0.05, 0.99)
                deals.applyJev(d.id, px, pr, px >= cfg.threshold, pct, reason, confidence)
                updated++
            }
            status.updateAndGet { it.copy(checkedTotal = it.checkedTotal + pending.size) }
        }
        return updated
    }

    private fun stateFor(email: com.discounteer.repo.EmailRecord, pending: List<com.discounteer.repo.Deal>): String {
        val body = if (email.htmlBody != null || email.textBody != null) {
            com.discounteer.extract.HtmlContent.parse(email.htmlBody, email.textBody).text
        } else {
            pending.joinToString("\n") { "${it.title}. ${it.description}" } // body pruned by retention
        }
        return buildString {
            appendLine("From: ${email.fromName} <${email.fromAddress}>")
            appendLine("Subject: ${email.subject}")
            appendLine()
            append(body.take(6000))
        }
    }

    private fun Double.roundToInt() = kotlin.math.round(this).toInt()
}
