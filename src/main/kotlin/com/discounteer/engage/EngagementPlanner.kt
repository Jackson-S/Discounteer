package com.discounteer.engage

import com.discounteer.extract.LinkClassifier
import com.discounteer.extract.LinkClassifier.Kind
import com.discounteer.extract.ParsedContent
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

data class PlannedTask(val kind: String, val url: String?, val at: Instant)

/**
 * Plans human-looking engagement for one email: an "open" (loading its remote images, which includes tracking
 * pixels) some minutes after arrival, then sometimes one or two clicks on safe content links. Double opt-in
 * confirmation emails get their confirm link clicked instead.
 */
object EngagementPlanner {
    fun plan(
        now: Instant,
        receivedAt: Instant,
        content: ParsedContent,
        listUnsubscribe: String?,
        isConfirmation: Boolean,
        autoConfirm: Boolean,
        clickProbability: Double,
        random: Random = Random.Default,
    ): List<PlannedTask> {
        val unsub = LinkClassifier.unsubscribeUrls(listUnsubscribe)
        val classified = content.links.distinctBy { it.url }.map { it to LinkClassifier.classify(it.url, it.text, unsub) }

        if (isConfirmation) {
            if (!autoConfirm) return emptyList()
            val confirm = classified.firstOrNull { it.second == Kind.CONFIRM }?.first?.url
                ?: classified.firstOrNull { it.second != Kind.UNSAFE && LinkClassifier.looksLikeConfirmUrl(it.first.url) }?.first?.url
                ?: return emptyList()
            return listOf(PlannedTask("confirm", confirm, now.plusSeconds(random.nextLong(60, 300))))
        }

        val tasks = ArrayList<PlannedTask>()
        val age = Duration.between(receivedAt, now)
        // Fresh mail gets opened within ~1.5h; a backlog (first sync) is spread over several hours.
        val openDelayMinutes = if (age < Duration.ofHours(6)) random.nextLong(2, 90) else random.nextLong(1, 360)
        val openAt = now.plus(Duration.ofMinutes(openDelayMinutes)).plusSeconds(random.nextLong(0, 60))
        tasks += PlannedTask("open", null, openAt)

        if (random.nextDouble() < clickProbability) {
            val candidates = classified.filter { it.second == Kind.CTA }.map { it.first.url }
                .ifEmpty { classified.filter { it.second == Kind.CONTENT }.map { it.first.url } }
            if (candidates.isNotEmpty()) {
                val count = if (candidates.size > 1 && random.nextDouble() < 0.25) 2 else 1
                var at = openAt.plusSeconds(random.nextLong(15, 480))
                for (url in candidates.shuffled(random).take(count)) {
                    tasks += PlannedTask("click", url, at)
                    at = at.plusSeconds(random.nextLong(10, 180))
                }
            }
        }
        return tasks
    }
}
