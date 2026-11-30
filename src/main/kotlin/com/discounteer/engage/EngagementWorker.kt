package com.discounteer.engage

import com.discounteer.Config
import com.discounteer.extract.HtmlContent
import com.discounteer.repo.EmailRepo
import com.discounteer.repo.EngagementRepo
import com.discounteer.repo.EngagementTask
import com.discounteer.repo.SenderRepo
import com.discounteer.repo.UserRepo
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

/** Executes due engagement tasks. One task at a time keeps memory and outbound traffic modest. */
class EngagementWorker(
    private val config: Config,
    private val tasks: EngagementRepo,
    private val emails: EmailRepo,
    private val senders: SenderRepo,
    private val users: UserRepo,
    private val fetcher: Fetcher,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val random: Random = Random.Default,
) {
    private val log = LoggerFactory.getLogger(EngagementWorker::class.java)

    companion object { const val MAX_IMAGES = 40 }

    /** Runs one batch of due tasks; returns how many were processed. */
    fun runDue(limit: Int = 10): Int {
        val due = tasks.claimDue(limit)
        for (t in due) runCatching { execute(t) }.onFailure {
            log.warn("Engagement task {} crashed: {}", t.id, it.toString())
            tasks.complete(t.id, "failed", null, it.toString())
        }
        return due.size
    }

    fun execute(t: EngagementTask) {
        val email = emails.byId(t.emailId) ?: run { tasks.complete(t.id, "skipped", null, "email deleted"); return }
        val user = users.byId(t.userId) ?: return
        val sender = email.senderId?.let { senders.byId(it) }
        if (!config.engagementEnabled || sender?.engagementEnabled == false) {
            tasks.complete(t.id, "skipped", null, "engagement disabled")
            return
        }
        when (t.kind) {
            "open" -> {
                val html = email.htmlBody
                if (html == null) {
                    tasks.complete(t.id, "done", null, "no html; marked read only")
                } else {
                    val images = HtmlContent.parse(html, null).images.take(MAX_IMAGES)
                    var ok = 0
                    var blocked = 0
                    for (img in images) {
                        val r = fetcher.get(img, image = true, vetRedirects = false)
                        if (r.ok) ok++ else if (r.note.startsWith("blocked")) blocked++
                        sleep(random.nextLong(40, 300))
                    }
                    tasks.complete(t.id, "done", null, "loaded $ok/${images.size} images" + if (blocked > 0) " ($blocked blocked)" else "")
                }
                emails.requestMarkRead(email.id)
            }
            "click", "confirm" -> {
                val url = t.url ?: run { tasks.complete(t.id, "skipped", null, "no url"); return }
                if (t.kind == "confirm" && !user.autoConfirm) { tasks.complete(t.id, "skipped", null, "auto-confirm disabled"); return }
                val r = fetcher.get(url, image = false, vetRedirects = t.kind == "click")
                when {
                    r.ok -> tasks.complete(t.id, "done", r.status, "${r.note} after ${r.hops} redirect(s)")
                    r.note.startsWith("blocked") || r.note.startsWith("stopped") -> tasks.complete(t.id, "skipped", r.status, r.note)
                    // 4xx from the site is a final answer; network errors and 5xx get retried.
                    r.status != null && r.status in 400..499 -> tasks.complete(t.id, "failed", r.status, r.note)
                    t.attempts >= 3 -> tasks.complete(t.id, "failed", r.status, r.note)
                    else -> tasks.retryAt(t.id, Instant.now().plus(Duration.ofMinutes(10L * t.attempts)), r.note)
                }
            }
            else -> tasks.complete(t.id, "skipped", null, "unknown kind")
        }
    }
}
