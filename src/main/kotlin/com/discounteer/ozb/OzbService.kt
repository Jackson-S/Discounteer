package com.discounteer.ozb

import com.discounteer.db.Db
import com.discounteer.db.Row
import com.discounteer.repo.SettingsRepo
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

data class OzbMatch(val item: OzbItem, val watchId: Long, val watchName: String, val matchedAt: Instant, val status: String, val roundupSentAt: Instant?)

class OzbRepo(private val db: Db) {
    private fun Row.toItem() = OzbItem(
        id = long("id"), title = str("title"), link = str("link"), merchantUrl = strOrNull("merchant_url"),
        merchantHost = strOrNull("merchant_host"), store = strOrNull("store"), price = strOrNull("price"), summary = str("summary"),
        image = strOrNull("image"),
        tags = str("tags").lines().filter { it.isNotBlank() }.mapNotNull { l -> l.split('|', limit = 3).takeIf { it.size == 3 }?.let { OzbTag(it[0], it[1], it[2]) } },
        votesPos = int("votes_pos"), votesNeg = int("votes_neg"), comments = int("comments"), expiresAt = instantOrNull("expires_at"),
        publishedAt = instant("published_at"), author = strOrNull("author"),
    )

    private fun Row.toWatch() = OzbWatch(
        id = long("id"), userId = long("user_id"), name = str("name"), keywords = OzbWatch.terms(str("keywords")),
        sites = OzbWatch.terms(str("sites")), tags = OzbWatch.terms(str("tags")), exclude = OzbWatch.terms(str("exclude")),
        minVotes = int("min_votes"), inRoundup = bool("in_roundup"), enabled = bool("enabled"),
    )

    fun upsertItems(items: List<OzbItem>) = db.tx {
        for (i in items) update(
            """INSERT INTO ozb_items (id, title, link, merchant_url, merchant_host, store, price, summary, image, tags, votes_pos,
                 votes_neg, comments, expires_at, published_at, author)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (id) DO UPDATE SET title = EXCLUDED.title, price = EXCLUDED.price, votes_pos = EXCLUDED.votes_pos,
                 votes_neg = EXCLUDED.votes_neg, comments = EXCLUDED.comments, expires_at = EXCLUDED.expires_at,
                 image = COALESCE(EXCLUDED.image, ozb_items.image), updated_at = now()""",
            i.id, i.title, i.link, i.merchantUrl, i.merchantHost, i.store, i.price, i.summary, i.image,
            i.tags.joinToString("\n") { "${it.kind}|${it.slug}|${it.name.replace('\n', ' ')}" }, i.votesPos, i.votesNeg, i.comments,
            i.expiresAt, i.publishedAt, i.author,
        )
    }

    fun recentItems(days: Int, limit: Int = 1000): List<OzbItem> = db.query(
        "SELECT * FROM ozb_items WHERE published_at > now() - make_interval(days => ?) ORDER BY published_at DESC LIMIT ?", days, limit,
    ) { it.toItem() }

    fun itemCount(): Int = db.one("SELECT count(*) AS n FROM ozb_items") { it.int("n") } ?: 0

    fun watches(userId: Long) = db.query("SELECT * FROM ozb_watches WHERE user_id = ? ORDER BY name, id", userId) { it.toWatch() }
    fun watch(id: Long, userId: Long) = db.one("SELECT * FROM ozb_watches WHERE id = ? AND user_id = ?", id, userId) { it.toWatch() }
    fun enabledWatches() = db.query("SELECT * FROM ozb_watches WHERE enabled") { it.toWatch() }
    fun hasEnabledWatches(): Boolean = db.one("SELECT EXISTS (SELECT 1 FROM ozb_watches WHERE enabled) AS x") { it.bool("x") } ?: false

    data class WatchInput(
        val name: String, val keywords: String, val sites: String, val tags: String, val exclude: String,
        val minVotes: Int, val inRoundup: Boolean, val enabled: Boolean,
    )

    fun createWatch(userId: Long, w: WatchInput): Long = db.insert(
        """INSERT INTO ozb_watches (user_id, name, keywords, sites, tags, exclude, min_votes, in_roundup, enabled)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
        userId, w.name, w.keywords, w.sites, w.tags, w.exclude, w.minVotes, w.inRoundup, w.enabled,
    )

    fun updateWatch(id: Long, userId: Long, w: WatchInput) = db.update(
        """UPDATE ozb_watches SET name = ?, keywords = ?, sites = ?, tags = ?, exclude = ?, min_votes = ?, in_roundup = ?, enabled = ?
           WHERE id = ? AND user_id = ?""",
        w.name, w.keywords, w.sites, w.tags, w.exclude, w.minVotes, w.inRoundup, w.enabled, id, userId,
    )

    fun deleteWatch(id: Long, userId: Long) = db.update("DELETE FROM ozb_watches WHERE id = ? AND user_id = ?", id, userId)

    /** Records a match; returns true when it's new. */
    fun addMatch(watch: OzbWatch, itemId: Long): Boolean = db.update(
        "INSERT INTO ozb_matches (watch_id, item_id, user_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", watch.id, itemId, watch.userId,
    ) > 0

    /** After a watch is edited, drops undecided matches that no longer fit (dismissed and already-sent ones are kept). */
    fun pruneMatches(watchId: Long, keepItemIds: Set<Long>) {
        db.update(
            "DELETE FROM ozb_matches WHERE watch_id = ? AND status = 'active' AND roundup_sent_at IS NULL AND NOT (item_id = ANY(?))",
            watchId, keepItemIds.toLongArray(),
        )
    }

    private val matchSelect = """
        SELECT i.*, m.watch_id, w.name AS watch_name, m.matched_at, m.status, m.roundup_sent_at
        FROM ozb_matches m JOIN ozb_items i ON i.id = m.item_id JOIN ozb_watches w ON w.id = m.watch_id
    """.trimIndent()

    private fun Row.toMatch() = OzbMatch(toItem(), long("watch_id"), str("watch_name"), instant("matched_at"), str("status"), instantOrNull("roundup_sent_at"))

    fun matches(userId: Long, watchId: Long?, status: String?, includeExpired: Boolean, limit: Int, offset: Int): Pair<List<OzbMatch>, Int> {
        val where = StringBuilder("m.user_id = ?")
        val params = mutableListOf<Any?>(userId)
        if (watchId != null) { where.append(" AND m.watch_id = ?"); params += watchId }
        if (status != null && status != "all") { where.append(" AND m.status = ?"); params += status }
        if (!includeExpired) where.append(" AND (i.expires_at IS NULL OR i.expires_at > now())")
        val total = db.one(
            "SELECT count(*) AS n FROM ozb_matches m JOIN ozb_items i ON i.id = m.item_id WHERE $where", *params.toTypedArray(),
        ) { it.int("n") } ?: 0
        val rows = db.query("$matchSelect WHERE $where ORDER BY i.published_at DESC LIMIT ? OFFSET ?", *(params + limit + offset).toTypedArray()) { it.toMatch() }
        return rows to total
    }

    fun setMatchStatus(userId: Long, watchId: Long, itemId: Long, status: String) = db.update(
        "UPDATE ozb_matches SET status = ? WHERE user_id = ? AND watch_id = ? AND item_id = ?", status, userId, watchId, itemId,
    )

    /** Unsent, live matches from watches that feed the round-up. One row per item even if several watches matched. */
    fun forRoundup(userId: Long, limit: Int = 40): List<OzbMatch> = db.query(
        """$matchSelect
           WHERE m.user_id = ? AND m.status = 'active' AND m.roundup_sent_at IS NULL AND w.in_roundup AND w.enabled
             AND (i.expires_at IS NULL OR i.expires_at > now())
           ORDER BY i.published_at DESC LIMIT ?""",
        userId, limit * 3,
    ) { it.toMatch() }.distinctBy { it.item.id }.take(limit)

    fun markRoundupSent(userId: Long, itemIds: List<Long>) {
        if (itemIds.isNotEmpty()) db.update(
            "UPDATE ozb_matches SET roundup_sent_at = now() WHERE user_id = ? AND item_id = ANY(?) AND roundup_sent_at IS NULL", userId, itemIds.toLongArray(),
        )
    }

    fun matchCounts(userId: Long, includeExpired: Boolean = false): Map<Long, Int> = db.query(
        """SELECT m.watch_id, count(*) AS n FROM ozb_matches m JOIN ozb_items i ON i.id = m.item_id
           WHERE m.user_id = ? AND m.status = 'active' AND (? OR i.expires_at IS NULL OR i.expires_at > now()) GROUP BY m.watch_id""",
        userId, includeExpired,
    ) { it.long("watch_id") to it.int("n") }.toMap()

    /** Old items (and with them their matches) are dropped after [days]. */
    fun prune(days: Int = 60) = db.update("DELETE FROM ozb_items WHERE published_at < now() - make_interval(days => ?)", days)

    /** Every distinct OzBargain classification seen so far, for resolving a watch term to its feed. */
    fun knownTags(): List<OzbTag> = db.query("SELECT DISTINCT unnest(string_to_array(tags, E'\\n')) AS t FROM ozb_items") { it.str("t") }
        .mapNotNull { l -> l.split('|', limit = 3).takeIf { it.size == 3 }?.let { OzbTag(it[0], it[1], it[2]) } }
}

/** Polls OzBargain's RSS feeds politely and turns new items into matches for users' watches. */
class OzbService(
    private val settings: SettingsRepo,
    private val repo: OzbRepo,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build(),
    /** Where brand/product/tag feeds live (overridable in tests). */
    private val baseUrl: String = "https://www.ozbargain.com.au",
    /** Pause between history requests, to be gentle with OzBargain. */
    private val historyDelayMillis: Long = 1500,
) {
    private val log = LoggerFactory.getLogger(OzbService::class.java)

    companion object {
        const val DEFAULT_FEED = "https://www.ozbargain.com.au/deals/feed"
        const val USER_AGENT = "Discounteer/0.1 (self-hosted deal tracker; RSS reader; polls every few minutes)"
        const val HISTORY_MAX_REQUESTS = 12
        val HISTORY_COOLDOWN: Duration = Duration.ofHours(6)

        fun validFeed(url: String): Boolean = runCatching {
            val u = URI(url.trim())
            u.scheme == "https" && (u.host == "ozbargain.com.au" || u.host.endsWith(".ozbargain.com.au"))
        }.getOrDefault(false)
    }

    data class Status(val lastFetchAt: Instant? = null, val lastError: String? = null, val lastNewItems: Int = 0, val lastNewMatches: Int = 0)

    private val status = AtomicReference(Status())
    private val validators = ConcurrentHashMap<String, Pair<String?, String?>>() // url -> (ETag, Last-Modified)

    fun status() = status.get()
    fun feeds(): List<String> = settings.get("ozb_feeds")?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.ifEmpty { null } ?: listOf(DEFAULT_FEED)
    fun intervalMinutes(): Int = settings.get("ozb_interval_minutes")?.toIntOrNull()?.coerceIn(5, 240) ?: 10
    /** Keep fetching the main feed even when nobody has a watch, so new watches have history to match. */
    fun alwaysCollect(): Boolean = settings.get("ozb_always_collect")?.toBoolean() ?: false
    fun retentionDays(): Int = settings.get("ozb_retention_days")?.toIntOrNull()?.coerceIn(7, 365) ?: 60

    fun saveOptions(alwaysCollect: Boolean, retentionDays: Int) {
        settings.set("ozb_always_collect", alwaysCollect.toString())
        settings.set("ozb_retention_days", retentionDays.coerceIn(7, 365).toString())
    }

    fun prune() = repo.prune(retentionDays())

    fun saveConfig(feeds: List<String>, intervalMinutes: Int) {
        val clean = feeds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        clean.firstOrNull { !validFeed(it) }?.let { throw IllegalArgumentException("Not an OzBargain HTTPS feed: $it") }
        settings.set("ozb_feeds", clean.ifEmpty { listOf(DEFAULT_FEED) }.joinToString("\n"))
        settings.set("ozb_interval_minutes", intervalMinutes.coerceIn(5, 240).toString())
    }

    /** Fetches when due and someone has an enabled watch. */
    fun refreshIfDue(now: Instant = Instant.now()): Int {
        val last = status.get().lastFetchAt
        if (last != null && last.plus(Duration.ofMinutes(intervalMinutes().toLong())).isAfter(now)) return 0
        if (!alwaysCollect() && !repo.hasEnabledWatches()) return 0
        return refresh()
    }

    /** Fetches every feed now; returns the number of new matches. */
    fun refresh(): Int {
        val fetched = LinkedHashMap<Long, OzbItem>()
        var error: String? = null
        for (url in feeds()) {
            try {
                fetch(url)?.forEach { fetched.putIfAbsent(it.id, it) }
            } catch (e: Exception) {
                error = "$url: ${e.message ?: e::class.simpleName}"
                log.warn("OzBargain feed {} failed: {}", url, e.toString())
            }
        }
        val newMatches = storeAndMatch(fetched.values.toList())
        status.set(Status(Instant.now(), error, fetched.size, newMatches))
        return newMatches
    }

    /** Saves items and matches them against every enabled watch; returns the number of new matches. */
    private fun storeAndMatch(items: List<OzbItem>): Int {
        if (items.isEmpty()) return 0
        repo.upsertItems(items)
        var n = 0
        val watches = repo.enabledWatches()
        for (item in items) for (w in watches) if (OzbMatcher.matches(w, item) && repo.addMatch(w, item.id)) n++
        return n
    }

    data class HistoryResult(val feedsChecked: Int, val itemsFound: Int, val newMatches: Int, val feeds: List<String>, val unresolved: List<String>)

    private val historyFetchedAt = ConcurrentHashMap<String, Instant>()

    /**
     * Looks back through OzBargain's history for a watch's brands, products and tags. OzBargain publishes an RSS
     * feed for each brand, product, tag and category page (the page URL + /feed), and those reach much further
     * back than the main feed. Only the watch's OzBargain-tag entries are used: each is resolved to a page seen
     * in stored deals, otherwise tried as a product, brand, tag, then category slug. Keyword-only and
     * store-only watches have no such feed and rely on ongoing collection.
     */
    fun history(watch: OzbWatch): HistoryResult {
        val known = repo.knownTags()
        val order = listOf("product", "brand", "tag", "event", "cat")
        val cutoff = Instant.now().minus(Duration.ofDays(retentionDays().toLong()))
        val found = LinkedHashMap<Long, OzbItem>()
        val used = ArrayList<String>()
        val unresolved = ArrayList<String>()
        var requests = 0
        for (term in watch.tags) {
            val slug = OzbMatcher.slug(term)
            val exact = known.filter { it.name.equals(term, true) || it.slug.equals(slug, true) }
                .sortedBy { order.indexOf(it.kind) }.map { "/${it.kind}/${it.slug}/feed" }
            val paths = (exact + if (slug.length >= 2) listOf("product", "brand", "tag", "cat").map { "/$it/$slug/feed" } else emptyList()).distinct()
            var resolved = false
            for (path in paths) {
                val url = baseUrl + path
                val last = historyFetchedAt[url]
                if (last != null && last.plus(HISTORY_COOLDOWN).isAfter(Instant.now())) { used += path; resolved = true; break }
                if (requests >= HISTORY_MAX_REQUESTS) break
                if (requests > 0 && historyDelayMillis > 0) Thread.sleep(historyDelayMillis)
                requests++
                val items = try { fetchPage(url) } catch (e: Exception) { log.debug("history feed {} failed: {}", url, e.toString()); null } ?: continue
                historyFetchedAt[url] = Instant.now()
                used += path
                resolved = true
                items.filter { it.publishedAt.isAfter(cutoff) }.forEach { found.putIfAbsent(it.id, it) }
                break
            }
            if (!resolved) unresolved += term
        }
        val before = repo.matchCounts(watch.userId, includeExpired = true)[watch.id] ?: 0
        storeAndMatch(found.values.toList())
        val after = repo.matchCounts(watch.userId, includeExpired = true)[watch.id] ?: 0
        return HistoryResult(requests, found.size, (after - before).coerceAtLeast(0), used, unresolved)
    }

    /** One feed page; null when the page doesn't exist or isn't a feed. */
    private fun fetchPage(url: String): List<OzbItem>? {
        val req = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(30))
            .header("User-Agent", USER_AGENT).header("Accept", "application/rss+xml, application/xml;q=0.9, */*;q=0.5").GET().build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (res.statusCode() == 404) return null
        if (res.statusCode() !in 200..299) throw IllegalStateException("HTTP ${res.statusCode()}")
        if (!res.body().contains("<rss")) return null
        return OzbParser.parse(res.body())
    }

    /** Re-applies one watch to recent items (after it is created or edited). Returns the number of current matches. */
    fun rematch(watch: OzbWatch): Int {
        val hits = repo.recentItems(retentionDays(), 5000).filter { OzbMatcher.matches(watch, it) }
        hits.forEach { repo.addMatch(watch, it.id) }
        repo.pruneMatches(watch.id, hits.map { it.id }.toSet())
        return hits.size
    }

    fun preview(watch: OzbWatch, limit: Int = 30): List<OzbItem> =
        repo.recentItems(retentionDays(), 5000).filter { OzbMatcher.matches(watch, it) }.take(limit)

    private fun fetch(url: String): List<OzbItem>? {
        val b = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(30))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/rss+xml, application/xml;q=0.9, */*;q=0.5")
        validators[url]?.let { (etag, modified) ->
            etag?.let { b.header("If-None-Match", it) }
            modified?.let { b.header("If-Modified-Since", it) }
        }
        val res = http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString())
        if (res.statusCode() == 304) return null
        if (res.statusCode() !in 200..299) throw IllegalStateException("HTTP ${res.statusCode()}")
        validators[url] = res.headers().firstValue("etag").orElse(null) to res.headers().firstValue("last-modified").orElse(null)
        return OzbParser.parse(res.body())
    }
}
