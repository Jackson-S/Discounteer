package com.discounteer.extract

/**
 * Decides which links in a marketing email are safe to "click" for engagement purposes.
 * Anything that could unsubscribe, change preferences, touch an account or report spam is UNSAFE.
 */
object LinkClassifier {
    enum class Kind { CTA, CONTENT, CONFIRM, IGNORE, UNSAFE }

    private val UNSAFE_TEXT = Regex(
        "(?i)unsub|opt[\\s-]?out|preference|manage\\s+(your\\s+)?(subscription|email|notification|account|communication)|" +
            "email\\s+settings|update\\s+(your\\s+)?(profile|details|email|info)|subscription|remove\\s+me|" +
            "leave\\s+(this\\s+)?list|stop\\s+(receiving|emails|sending)|\\bsign\\s?(in|up|out)\\b|\\blog\\s?(in|out)\\b|" +
            "password|privacy|\\bterms\\b|report\\s+(spam|abuse|this)|forward\\s+(to|this)|refer\\s+a\\s+friend|delete|cancel|" +
            "not\\s+interested|fewer\\s+emails|less\\s+often|change\\s+(how|your)|contact\\s+us|customer\\s+(service|care)|" +
            "help\\s+cent|\\baccount\\b|\\bverify\\b|\\bconfirm\\b|why\\s+did\\s+i\\s+get",
    )
    private val UNSAFE_URL = Regex(
        "(?i)unsub|opt[-_]?out|optout|/preferences?\\b|preference[-_]?cent|manage[-_]?(subscription|preferences|email)|" +
            "email[-_]?settings|/subscriptions?\\b|/account\\b|/my-?account|/login|/signin|/sign-in|/logout|/password|" +
            "/privacy|/terms|report[-_]?(spam|abuse)|/delete|/cancel|list-manage\\.com/(unsubscribe|profile)|/remove\\b|" +
            "/profile\\b|/forward\\b",
    )
    private val CONFIRM_TEXT = Regex(
        "(?i)\\b(confirm|verify|activate)\\b.{0,30}\\b(subscription|email|sign[- ]?up|address|newsletter)\\b|" +
            "yes,?\\s+(subscribe|sign me up|count me in|i want)|^\\s*(confirm|verify)(\\s+(now|here|me))?\\s*!?\\s*$|click\\s+(here\\s+)?to\\s+confirm",
    )
    private val CONFIRM_URL = Regex("(?i)confirm|verify|opt-?in|double[-_]?opt|activate|subscribe/(yes|confirm)")
    private val CTA_TEXT = Regex(
        "(?i)\\b(shop|redeem|claim|apply|unlock|get\\s+(the|my|your|it|offer|deal|code|started|yours)|use\\s+(code|offer|it)|" +
            "buy|order\\s+now|start\\s+shopping|view\\s+(offer|deal|sale|collection|products?)|see\\s+(the\\s+)?(deal|offer|sale|more)|" +
            "discover|explore|browse|learn\\s+more|save\\s+now|grab|book\\s+now|treat\\s+yourself|find\\s+out)\\b",
    )
    private val IGNORE_HOSTS = Regex(
        "(?i)(^|\\.)(facebook|fb|instagram|twitter|x|tiktok|youtube|youtu|pinterest|linkedin|snapchat|threads|whatsapp|" +
            "apps\\.apple|play\\.google|itunes\\.apple|t\\.me)\\.(com|be|net|me|org)$|^(apps\\.apple\\.com|play\\.google\\.com|x\\.com|t\\.me)$",
    )

    fun classify(url: String, text: String, unsubscribeUrls: Set<String> = emptySet()): Kind {
        val u = url.trim()
        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) return Kind.UNSAFE
        if (u in unsubscribeUrls) return Kind.UNSAFE
        val host = hostOf(u) ?: return Kind.UNSAFE
        if (CONFIRM_TEXT.containsMatchIn(text) && !Regex("(?i)unsub|opt[-_ ]?out").containsMatchIn(u + text)) return Kind.CONFIRM
        if (UNSAFE_TEXT.containsMatchIn(text) || UNSAFE_URL.containsMatchIn(u)) return Kind.UNSAFE
        if (IGNORE_HOSTS.containsMatchIn(host)) return Kind.IGNORE
        if (CTA_TEXT.containsMatchIn(text)) return Kind.CTA
        return Kind.CONTENT
    }

    /** Used to vet every redirect hop when following a click. */
    fun isUnsafeUrl(url: String): Boolean = UNSAFE_URL.containsMatchIn(url)

    fun looksLikeConfirmUrl(url: String): Boolean = CONFIRM_URL.containsMatchIn(url) && !Regex("(?i)unsub|opt[-_]?out").containsMatchIn(url)

    /** Extracts http(s) URLs from a List-Unsubscribe header value. */
    fun unsubscribeUrls(listUnsubscribe: String?): Set<String> =
        listUnsubscribe?.let { h -> Regex("<(https?://[^>]+)>").findAll(h).map { it.groupValues[1].trim() }.toSet() } ?: emptySet()

    private fun hostOf(url: String): String? = runCatching { java.net.URI(url.replace(" ", "%20")).host?.lowercase() }.getOrNull()
}
