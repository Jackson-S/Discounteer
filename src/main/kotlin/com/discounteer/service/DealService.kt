package com.discounteer.service

import com.discounteer.Config
import com.discounteer.db.Db
import com.discounteer.engage.EngagementPlanner
import com.discounteer.extract.EmailInput
import com.discounteer.extract.Extraction
import com.discounteer.extract.HeuristicExtractor
import com.discounteer.extract.LlmResult
import com.discounteer.mail.ParsedMail
import com.discounteer.repo.DealRepo
import com.discounteer.repo.EmailRecord
import com.discounteer.repo.EmailRepo
import com.discounteer.repo.EngagementRepo
import com.discounteer.repo.MailAccount
import com.discounteer.repo.NewEmail
import com.discounteer.repo.SenderRepo
import com.discounteer.repo.User
import org.slf4j.LoggerFactory
import java.time.Instant
import kotlin.random.Random

fun EmailRecord.toInput(user: User) = EmailInput(
    subject = subject, fromAddress = fromAddress, fromName = fromName, text = textBody, html = htmlBody,
    receivedAt = receivedAt, zone = user.zone, listUnsubscribe = listUnsubscribe, listId = listId,
)

class DealService(private val db: Db, private val deals: DealRepo, private val emails: EmailRepo) {

    /**
     * Merges an LLM result into an email's deals. Deals the user has acted on, or that already went out in a
     * round-up, are kept (and refreshed if the LLM found the same code); untouched heuristic deals are replaced.
     */
    fun applyLlm(email: EmailRecord, result: LlmResult) = db.tx {
        val existing = deals.forEmail(this, email.id)
        val remaining = result.deals.toMutableList()
        val toDelete = ArrayList<Long>()
        for (d in existing) {
            val match = remaining.firstOrNull { c -> c.code != null && c.code.equals(d.code, ignoreCase = true) }
                ?: remaining.firstOrNull { c -> c.code == null && d.code == null && c.kind.db == d.kind }
            when {
                match != null -> { deals.replaceWith(this, d.id, match, "llm"); remaining.remove(match) }
                d.status == "active" && d.roundupSentAt == null -> toDelete += d.id
            }
        }
        deals.delete(this, toDelete)
        for (c in remaining) deals.insert(this, email.userId, email.id, email.senderId, c, "llm")
        emails.markLlmDone(this, email.id, result.isPromotional || result.deals.isNotEmpty(), result.isConfirmation)
    }

    /** Re-runs heuristics for an email (keeping deals the user has acted on) and queues it for the LLM again. */
    fun reprocess(email: EmailRecord, user: User): Extraction {
        val ex = HeuristicExtractor.extract(email.toInput(user))
        db.tx {
            val existing = deals.forEmail(this, email.id)
            deals.delete(this, existing.filter { it.status == "active" && it.roundupSentAt == null }.map { it.id })
            val keptCodes = existing.filter { it.status != "active" || it.roundupSentAt != null }.mapNotNull { it.code?.uppercase() }.toSet()
            ex.deals.filter { it.code == null || it.code.uppercase() !in keptCodes }
                .forEach { deals.insert(this, email.userId, email.id, email.senderId, it, "heuristic") }
            emails.setHeuristicResult(this, email.id, ex.isPromotional, ex.isConfirmation)
        }
        emails.resetLlm(email.id)
        return ex
    }
}

class IngestService(
    private val db: Db,
    private val config: Config,
    private val senders: SenderRepo,
    private val emails: EmailRepo,
    private val deals: DealRepo,
    private val engagement: EngagementRepo,
    private val random: Random = Random.Default,
) {
    private val log = LoggerFactory.getLogger(IngestService::class.java)

    data class Outcome(val emailId: Long?, val inserted: Boolean, val extraction: Extraction?, val senderEngagement: Boolean)

    fun ingest(account: MailAccount, user: User, mail: ParsedMail, folder: String, uid: Long, inSpam: Boolean, now: Instant = Instant.now()): Outcome {
        if (emails.exists(account.id, mail.messageId)) {
            emails.relocate(account.id, mail.messageId, folder, uid, inSpam)
            return Outcome(null, false, null, false)
        }
        val input = EmailInput(
            subject = mail.subject, fromAddress = mail.fromAddress, fromName = mail.fromName, text = mail.text, html = mail.html,
            receivedAt = mail.receivedAt, zone = user.zone, listUnsubscribe = mail.listUnsubscribe, listId = mail.listId,
        )
        val extraction = runCatching { HeuristicExtractor.extract(input) }
            .onFailure { log.warn("Heuristic extraction failed for {}: {}", mail.messageId, it.toString()) }
            .getOrNull()

        return db.tx {
            val sender = if (mail.fromAddress.isNotBlank()) senders.upsert(this, user.id, mail.fromAddress, mail.fromName, user.engagementEnabled) else null
            val (emailId, inserted) = emails.insertOrRelocate(
                this,
                NewEmail(
                    userId = user.id, accountId = account.id, senderId = sender?.id, messageId = mail.messageId, folder = folder,
                    uid = uid, subject = mail.subject, fromAddress = mail.fromAddress, fromName = mail.fromName,
                    receivedAt = mail.receivedAt, listId = mail.listId, listUnsubscribe = mail.listUnsubscribe,
                    textBody = mail.text, htmlBody = mail.html, sizeBytes = mail.sizeBytes, inSpam = inSpam,
                ),
            )
            if (!inserted) return@tx Outcome(emailId, false, null, sender?.engagementEnabled ?: false)
            if (extraction != null) {
                emails.setHeuristicResult(this, emailId, extraction.isPromotional, extraction.isConfirmation)
                extraction.deals.forEach { deals.insert(this, user.id, emailId, sender?.id, it, "heuristic") }
            }
            val engage = config.engagementEnabled && sender?.engagementEnabled == true && extraction != null &&
                (extraction.isPromotional || extraction.isConfirmation) && !extraction.isTransactional
            if (engage) {
                EngagementPlanner.plan(
                    now = now, receivedAt = mail.receivedAt, content = extraction.content, listUnsubscribe = mail.listUnsubscribe,
                    isConfirmation = extraction.isConfirmation, autoConfirm = user.autoConfirm,
                    clickProbability = user.clickProbability, random = random,
                ).forEach { engagement.schedule(this, user.id, emailId, it.kind, it.url, it.at) }
            }
            Outcome(emailId, true, extraction, sender?.engagementEnabled ?: false)
        }
    }

    /** Whether a message found in the spam folder should be moved back to the inbox. */
    fun shouldRescue(user: User, outcome: Outcome): Boolean {
        if (!user.rescueSpam || !outcome.senderEngagement) return false
        val ex = outcome.extraction ?: return false
        return !ex.isTransactional && (ex.isPromotional || ex.isConfirmation || ex.deals.isNotEmpty())
    }
}
