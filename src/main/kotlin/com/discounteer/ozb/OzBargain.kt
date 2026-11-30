package com.discounteer.ozb

import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** One classification attached to a deal: kind is cat, brand, product, tag or event. */
data class OzbTag(val kind: String, val slug: String, val name: String)

data class OzbItem(
    val id: Long,
    val title: String,
    val link: String,
    val merchantUrl: String?,
    val merchantHost: String?,
    val store: String?,
    val price: String?,
    val summary: String,
    val image: String?,
    val tags: List<OzbTag>,
    val votesPos: Int,
    val votesNeg: Int,
    val comments: Int,
    val expiresAt: Instant?,
    val publishedAt: Instant,
    val author: String?,
) {
    val netVotes get() = votesPos - votesNeg
}

/** Parses OzBargain's RSS (with its ozb:meta, media:thumbnail and dc:creator extensions). */
object OzbParser {
    private val NODE_ID = Regex("""/node/(\d+)""")
    private val GUID_ID = Regex("""^\s*(\d+)\b""")
    private val PRICE = Regex("""(?:A?\$|AU\$)\s?\d[\d,]*(?:\.\d{1,2})?""")
    private val FREE = Regex("""(?i)\bfree\b""")

    fun parse(xml: String): List<OzbItem> {
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        return doc.select("item").mapNotNull { item ->
            val link = item.selectFirst("link")?.text()?.trim().orEmpty()
            val id = NODE_ID.find(link)?.groupValues?.get(1)?.toLongOrNull()
                ?: item.selectFirst("guid")?.text()?.let { GUID_ID.find(it)?.groupValues?.get(1)?.toLongOrNull() }
                ?: return@mapNotNull null
            val title = item.selectFirst("title")?.text()?.trim().orEmpty()
            if (title.isEmpty()) return@mapNotNull null
            val meta = item.selectFirst("ozb|meta")
            val merchantUrl = meta?.attr("url")?.trim()?.takeIf { it.startsWith("http") }
            val descriptionHtml = item.selectFirst("description")?.text().orEmpty()
            val tags = item.select("category").mapNotNull { c ->
                val domain = c.attr("domain")
                val m = Regex("""ozbargain\.com\.au/(cat|brand|product|tag|event)/([^/?#]+)""").find(domain) ?: return@mapNotNull null
                OzbTag(m.groupValues[1], m.groupValues[2], c.text().trim())
            }
            OzbItem(
                id = id,
                title = title,
                link = link,
                merchantUrl = merchantUrl,
                merchantHost = merchantUrl?.let { runCatching { URI(it.replace(" ", "%20")).host?.lowercase()?.removePrefix("www.") }.getOrNull() },
                store = title.substringAfterLast(" @ ", "").trim().takeIf { it.isNotEmpty() && it.length <= 60 },
                price = PRICE.find(title)?.value?.replace(" ", "") ?: if (FREE.containsMatchIn(title)) "Free" else null,
                summary = Jsoup.parse(descriptionHtml).text().trim().take(400),
                image = meta?.attr("image")?.takeIf { it.startsWith("https://") }
                    ?: item.selectFirst("media|thumbnail")?.attr("url")?.takeIf { it.startsWith("https://") },
                tags = tags,
                votesPos = meta?.attr("votes-pos")?.toIntOrNull() ?: 0,
                votesNeg = meta?.attr("votes-neg")?.toIntOrNull() ?: 0,
                comments = meta?.attr("comment-count")?.toIntOrNull() ?: 0,
                expiresAt = meta?.attr("expiry")?.takeIf { it.isNotBlank() }?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() },
                publishedAt = item.selectFirst("pubDate")?.text()?.let {
                    runCatching { ZonedDateTime.parse(it.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
                } ?: Instant.now(),
                author = item.selectFirst("dc|creator")?.text()?.trim(),
            )
        }
    }
}

/** A user's saved filter. Each non-empty group must match (any term within a group); exclusions veto. */
data class OzbWatch(
    val id: Long,
    val userId: Long,
    val name: String,
    val keywords: List<String>,
    val sites: List<String>,
    val tags: List<String>,
    val exclude: List<String>,
    val minVotes: Int,
    val inRoundup: Boolean,
    val enabled: Boolean,
) {
    companion object {
        /** Splits a user's list on commas and new lines. */
        fun terms(raw: String): List<String> = raw.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
    }
}

object OzbMatcher {
    /** Matches whole words/phrases case-insensitively ("ssd" doesn't match "ssds..." mid-word, but "4tb ssd" works). */
    private fun phrase(term: String) = Regex("(?i)(?<![\\p{L}\\p{N}])" + Regex.escape(term.trim()) + "(?![\\p{L}\\p{N}])")

    /**
     * Whether [item] fits [w]. Expired deals still match (they're the deal history); the UI and round-ups
     * filter out expired ones. [now] is kept for callers that want to check expiry themselves.
     */
    @Suppress("UNUSED_PARAMETER")
    fun matches(w: OzbWatch, item: OzbItem, now: Instant = Instant.now()): Boolean {
        if (!w.enabled) return false
        if (item.netVotes < w.minVotes) return false
        val tagText = item.tags.joinToString("\n") { "${it.name}\n${it.slug.replace('-', ' ')}" }
        val haystack = item.title + "\n" + item.summary + "\n" + tagText
        if (w.exclude.any { phrase(it).containsMatchIn(haystack) }) return false
        if (w.keywords.isNotEmpty() && w.keywords.none { phrase(it).containsMatchIn(haystack) }) return false
        if (w.sites.isNotEmpty() && w.sites.none { siteMatches(it, item) }) return false
        if (w.tags.isNotEmpty() && w.tags.none { t -> item.tags.any { it.name.equals(t, true) || it.slug.equals(slug(t), true) } }) return false
        return true
    }

    /** "amazon.com.au" matches the merchant's domain (any subdomain); anything else is compared with the store name. */
    fun siteMatches(term: String, item: OzbItem): Boolean {
        val t = term.trim().lowercase().removePrefix("https://").removePrefix("http://").removePrefix("www.").trimEnd('/')
        if (t.isEmpty()) return false
        val host = item.merchantHost
        if (t.contains('.') && host != null && (host == t || host.endsWith(".$t"))) return true
        val store = item.store?.lowercase() ?: return false
        return store == t || phrase(t).containsMatchIn(store)
    }

    fun slug(s: String) = s.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
}
