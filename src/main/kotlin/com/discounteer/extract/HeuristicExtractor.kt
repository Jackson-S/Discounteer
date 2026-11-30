package com.discounteer.extract

import com.discounteer.extract.LinkClassifier.Kind

/**
 * Rules-based deal extraction. Always on, cheap, and deterministic. The optional LLM pass later
 * refines (or replaces) whatever this finds for an email.
 */
object HeuristicExtractor {

    private data class Offer(
        val kind: DealKind,
        val position: Int,
        val label: String,
        val percent: Double? = null,
        val amount: Double? = null,
        val currency: String? = null,
        val inSubject: Boolean,
    )

    private data class CodeHit(val code: String, val position: Int)

    private val TRANSACTIONAL = Regex(
        "(?i)\\b(order\\s+(confirm\\w*|#|no\\.?|number|received|shipped|update|status)|your\\s+order|receipt|invoice|has\\s+shipped|" +
            "out\\s+for\\s+delivery|been\\s+delivered|tracking\\s+(number|info)|password\\s+reset|reset\\s+your\\s+password|" +
            "security\\s+(alert|code)|verification\\s+code|one[- ]time\\s+(pass\\w*|code)|sign[- ]in\\s+(attempt|code)|login\\s+code|" +
            "refund|payment\\s+(received|failed|confirmation)|booking\\s+confirm\\w*)\\b",
    )
    private val CONFIRM_SUBJECT = Regex(
        "(?i)\\b(confirm|verify|activate)\\b.{0,40}\\b(subscription|email|sign[- ]?up|address|newsletter)\\b|please\\s+confirm|" +
            "one\\s+more\\s+step|almost\\s+(there|done)|double[- ]opt",
    )
    private val CONFIRM_BODY = Regex("(?i)\\b(confirm|verify)\\s+(your\\s+)?(subscription|email(\\s+address)?|sign[- ]?up)\\b")
    private val UNSUB_WORD = Regex("(?i)unsubscribe|opt[- ]out|manage\\s+(your\\s+)?preferences")

    // ---- codes ----
    private const val TOK = "([A-Za-z0-9][A-Za-z0-9_\\-]{1,23}[A-Za-z0-9])"
    private val CODE_PATTERNS = listOf(
        Regex("(?i)\\bcode\\b\\s*(?:is|:|-|–|—|=)?\\s*[:\\-]?\\s*[\"“'‘«\\[(]?\\s*$TOK"),
        Regex("(?i)\\b(?:use|enter|apply|redeem|quote|mention)\\s+[\"“'‘]?$TOK[\"”'’]?\\s+(?:at|in|during|on)\\s+(?:the\\s+)?(?:checkout|check-out|cart|basket|till|register|online)"),
        Regex("(?i)\\b(?:voucher|coupon)\\s*(?::|-|–)\\s*$TOK"),
    )
    private val CODE_SHAPE = Regex("^[A-Z0-9][A-Z0-9_-]*[A-Z0-9]$")
    private val STOPWORDS = setOf(
        "CODE", "CODES", "PROMO", "COUPON", "CHECKOUT", "OFF", "FREE", "SALE", "NOW", "HERE", "BELOW", "ABOVE", "AT", "THE", "AND",
        "FOR", "YOUR", "SHOP", "SAVE", "USE", "ENTER", "APPLY", "EMAIL", "NEWSLETTER", "ONLINE", "STORE", "TODAY", "ONLY", "DISCOUNT",
        "OFFER", "DEAL", "DEALS", "AUD", "USD", "EUR", "GBP", "NZD", "CAD", "SMS", "FAQ", "TCS", "GST", "VAT", "HTML", "URL", "HTTP",
        "HTTPS", "WWW", "COM", "UTC", "AEDT", "AEST", "ACDT", "AWST", "PST", "PDT", "EST", "EDT", "CST", "BST", "GMT", "AM", "PM",
        "YES", "NOT", "NEEDED", "REQUIRED", "NONE", "NEW", "ALL", "OUR", "YOU", "WITH", "THIS", "THAT", "ITEMS", "ORDER", "ORDERS",
        "APPLIED", "AUTOMATICALLY", "AUTO", "SHIPPING", "DELIVERY", "POSTCODE", "ZIP", "QR", "PIN", "TERMS", "CONDITIONS",
    )

    // ---- offers ----
    private const val CUR = "(A\\$|AU\\$|NZ\\$|C\\$|CA\\$|US\\$|\\$|€|£)"
    private const val NUM = "(\\d{1,4}(?:[.,]\\d{2})?)"
    private val PERCENT_A = Regex("(?i)(up\\s+to\\s+|an?\\s+extra\\s+|extra\\s+)?(\\d{1,2}(?:\\.\\d{1,2})?)\\s?%\\s*(?:off|discount|savings?|less)\\b")
    private val PERCENT_B = Regex("(?i)\\b(?:save|take|get|enjoy|receive|score)\\s+(up\\s+to\\s+|an?\\s+extra\\s+|extra\\s+)?(\\d{1,2}(?:\\.\\d{1,2})?)\\s?%")
    private val AMOUNT_A = Regex("(?i)(up\\s+to\\s+)?$CUR\\s?$NUM\\s*(off|discount|credit|voucher|e-?gift\\s*card|gift\\s*card|bonus|reward|back)\\b")
    private val AMOUNT_B = Regex("(?i)\\b(?:save|get|take|enjoy)\\s+(up\\s+to\\s+)?$CUR\\s?$NUM\\b")
    private val GIFT_CARD = Regex(
        "(?i)\\b(?:free|bonus|complimentary|receive\\s+an?|get\\s+an?|earn\\s+an?|claim\\s+(?:your|an?))\\s+(?:$CUR\\s?$NUM\\s+)?(e-?gift\\s*card|gift\\s*card|gift\\s*voucher|store\\s*credit|e-?voucher|bonus\\s*card)",
    )
    private val FREE_SHIP = Regex("(?i)\\bfree\\s+(?:express\\s+|standard\\s+|next[- ]day\\s+|2[- ]day\\s+|same[- ]day\\s+)?(?:shipping|delivery|postage)\\b")
    private val BOGO = Regex("(?i)\\b(buy\\s+one,?\\s+get\\s+one(?:\\s+free|\\s+half\\s+(?:off|price))?|bogo|2\\s*for\\s*1|two\\s+for\\s+one|buy\\s+(?:\\d|two|three),?\\s+get\\s+(?:\\d|one|two)(?:\\s+free)?)\\b")
    private val FREEBIE = Regex("(?i)\\bfree\\s+(gift|samples?|tote|mystery\\s+gift|item|product|coffee|drink|dessert|meal|treat|bonus\\s+item|upgrade|trial\\s+size)\\b")
    private val SALE = Regex(
        "(?i)\\b((?:private|secret|vip|members?'?|subscriber|insider|exclusive|early[- ]access|friends\\s*(?:&|and)\\s*family|flash|" +
            "clearance|warehouse|mid[- ]season|end[- ]of[- ]season|black\\s+friday|cyber\\s+monday|boxing\\s+day|click\\s+frenzy|stocktake)" +
            "\\s+(?:sale|event|access|offer|deals?))\\b|\\b(early\\s+access|pre-?sale)\\b",
    )

    fun extract(input: EmailInput): Extraction {
        val content = HtmlContent.parse(input.html, input.text)
        val body = content.text
        val full = input.subject + "\n\n" + body
        val subjectEnd = input.subject.length
        val unsubUrls = LinkClassifier.unsubscribeUrls(input.listUnsubscribe)
        val classified = content.links.map { it to LinkClassifier.classify(it.url, it.text, unsubUrls) }

        val promotional = input.listUnsubscribe != null || input.listId != null || UNSUB_WORD.containsMatchIn(body)
        val hasConfirmLink = classified.any { it.second == Kind.CONFIRM }
        val confirmation = hasConfirmLink && (CONFIRM_SUBJECT.containsMatchIn(input.subject) || CONFIRM_BODY.containsMatchIn(body))
        val transactional = TRANSACTIONAL.containsMatchIn(input.subject)
        if (transactional) return Extraction(promotional, false, true, emptyList(), content)

        val codes = findCodes(full, content.styledCodes)
        val offers = findOffers(full, subjectEnd)
        val expiries = ExpiryParser.findAll(full, input.receivedAt, input.zone)
        val emailExclusivity = Exclusivity.score(full)
        val ctaUrl = classified.firstOrNull { it.second == Kind.CTA }?.first?.url
            ?: classified.firstOrNull { it.second == Kind.CONTENT }?.first?.url

        val deals = ArrayList<DealCandidate>()
        val usedOffers = HashSet<Offer>()

        for (hit in codes) {
            // Prefer an offer in the same line as the code ("10% off with code X"), then the nearest one.
            val offer = offers.filter { it.kind != DealKind.SALE && kotlin.math.abs(it.position - hit.position) <= 300 && it !in usedOffers }
                .minByOrNull { o ->
                    val (a, b) = if (o.position < hit.position) o.position to hit.position else hit.position to o.position
                    val sameLine = full.indexOf('\n', a).let { it < 0 || it >= b }
                    (if (sameLine) 0 else 10_000) + kotlin.math.abs(o.position - hit.position)
                }
                ?: offers.filter { it.inSubject && it.kind != DealKind.SALE }.maxByOrNull { rank(it) }
            offer?.let(usedOffers::add)
            val ex = emailExclusivity.withCode(hit.code)
            val expiry = ExpiryParser.nearest(expiries, hit.position) ?: expiries.minByOrNull { it.at }?.at
            val kind = if (offer?.kind == DealKind.GIFT_CARD) DealKind.GIFT_CARD else DealKind.COUPON
            deals += DealCandidate(
                kind = kind,
                title = offer?.label ?: "Discount code",
                description = sentenceAround(full, hit.position),
                code = hit.code,
                percentOff = offer?.percent,
                amountOff = offer?.amount,
                currency = offer?.currency,
                url = ctaUrl,
                expiresAt = expiry,
                isExclusive = ex.isExclusive,
                exclusivityScore = ex.score,
                exclusivityReason = ex.reason,
                confidence = confidence(kind, offer != null, expiry != null, ex.score, promotional, offer?.inSubject == true),
            )
        }

        val remaining = offers.filter { it !in usedOffers }
        val primary = if (codes.isEmpty()) remaining.maxWithOrNull(compareBy<Offer> { rank(it) }.thenBy { if (it.inSubject) 1 else 0 }.thenBy { value(it) }.thenBy { -it.position }) else null
        val extraGiftCards = remaining.filter { it.kind == DealKind.GIFT_CARD && it != primary && it.label != primary?.label }
            .filter { g -> usedOffers.none { it.label == g.label } }
            .distinctBy { it.label }
        for (offer in listOfNotNull(primary) + extraGiftCards) {
            val expiry = ExpiryParser.nearest(expiries, offer.position) ?: expiries.minByOrNull { it.at }?.at
            deals += DealCandidate(
                kind = offer.kind,
                title = offer.label,
                description = sentenceAround(full, offer.position),
                percentOff = offer.percent,
                amountOff = offer.amount,
                currency = offer.currency,
                url = ctaUrl,
                expiresAt = expiry,
                isExclusive = emailExclusivity.isExclusive,
                exclusivityScore = emailExclusivity.score,
                exclusivityReason = emailExclusivity.reason,
                confidence = confidence(offer.kind, true, expiry != null, emailExclusivity.score, promotional, offer.inSubject),
            )
        }
        return Extraction(promotional, confirmation, false, deals, content)
    }

    private fun findCodes(full: String, styled: List<String>): List<CodeHit> {
        val hits = LinkedHashMap<String, Int>()
        for (p in CODE_PATTERNS) for (m in p.findAll(full)) {
            val raw = m.groupValues[1]
            val token = when {
                CODE_SHAPE.matches(raw) -> raw
                // Mixed-case codes such as "Summer24": accept when they contain both letters and digits.
                raw.length >= 5 && raw.any { it.isDigit() } && raw.any { it.isLetter() } && raw[0].isUpperCase() -> raw.uppercase()
                else -> continue
            }
            if (isPlausibleCode(token)) hits.putIfAbsent(token, m.groups[1]!!.range.first)
        }
        for (s in styled) {
            if (!isPlausibleCode(s) || s in hits) continue
            // A styled token only counts when the email talks about a code/coupon somewhere.
            if (!Regex("(?i)\\b(code|coupon|voucher|promo)\\b").containsMatchIn(full)) continue
            val idx = full.indexOf(s)
            if (idx >= 0) hits[s] = idx
        }
        return hits.entries.map { CodeHit(it.key, it.value) }.sortedBy { it.position }
    }

    internal fun isPlausibleCode(t: String): Boolean {
        if (t.length !in 3..25) return false
        if (!CODE_SHAPE.matches(t)) return false
        if (t in STOPWORDS) return false
        val letters = t.count { it.isLetter() }
        val digits = t.count { it.isDigit() }
        if (letters == 0 && digits < 5) return false // years, small numbers
        if (letters == 0 && Regex("^(19|20)\\d{2}$").matches(t)) return false
        if (letters <= 3 && digits == 0 && t.length <= 3) return false // e.g. "NEW", "ALL" variants
        return true
    }

    private fun findOffers(full: String, subjectEnd: Int): List<Offer> {
        val out = ArrayList<Offer>()
        fun inSubj(pos: Int) = pos < subjectEnd
        for (m in PERCENT_A.findAll(full) + PERCENT_B.findAll(full)) {
            val pct = m.groupValues[2].toDoubleOrNull() ?: continue
            if (pct <= 0 || pct > 95) continue
            val prefix = m.groupValues[1].trim().lowercase()
            val label = when {
                prefix.startsWith("up") -> "Up to ${fmt(pct)}% off"
                prefix.contains("extra") -> "Extra ${fmt(pct)}% off"
                else -> "${fmt(pct)}% off"
            }
            out += Offer(DealKind.PERCENT_OFF, m.range.first, label, percent = pct, inSubject = inSubj(m.range.first))
        }
        for (m in AMOUNT_A.findAll(full)) {
            val amt = parseAmount(m.groupValues[3]) ?: continue
            val cur = currency(m.groupValues[2])
            val suffix = m.groupValues[4].lowercase()
            val upTo = m.groupValues[1].isNotBlank()
            val sym = m.groupValues[2]
            val (kind, label) = when {
                suffix.contains("gift") -> DealKind.GIFT_CARD to "$sym${fmt(amt)} gift card"
                suffix == "credit" || suffix == "voucher" || suffix == "bonus" || suffix == "reward" || suffix == "back" ->
                    DealKind.GIFT_CARD to "$sym${fmt(amt)} $suffix"
                else -> DealKind.AMOUNT_OFF to "${if (upTo) "Up to " else ""}$sym${fmt(amt)} off"
            }
            out += Offer(kind, m.range.first, label, amount = amt, currency = cur, inSubject = inSubj(m.range.first))
        }
        for (m in AMOUNT_B.findAll(full)) {
            if (out.any { kotlin.math.abs(it.position - m.range.first) < 12 && it.amount != null }) continue
            val amt = parseAmount(m.groupValues[3]) ?: continue
            out += Offer(DealKind.AMOUNT_OFF, m.range.first, "Save ${m.groupValues[2]}${fmt(amt)}", amount = amt, currency = currency(m.groupValues[2]), inSubject = inSubj(m.range.first))
        }
        for (m in GIFT_CARD.findAll(full)) {
            if (out.any { it.kind == DealKind.GIFT_CARD && kotlin.math.abs(it.position - m.range.first) < 25 }) continue
            val amt = m.groupValues[2].takeIf { it.isNotEmpty() }?.let(::parseAmount)
            val label = if (amt != null) "${m.groupValues[1]}${fmt(amt)} ${m.groupValues[3].lowercase()}" else "Free ${m.groupValues[3].lowercase()}"
            out += Offer(DealKind.GIFT_CARD, m.range.first, label, amount = amt, currency = currency(m.groupValues[1]), inSubject = inSubj(m.range.first))
        }
        FREE_SHIP.findAll(full).firstOrNull()?.let { out += Offer(DealKind.FREE_SHIPPING, it.range.first, titleCase(it.value), inSubject = inSubj(it.range.first)) }
        BOGO.findAll(full).firstOrNull()?.let { out += Offer(DealKind.BOGO, it.range.first, titleCase(it.value), inSubject = inSubj(it.range.first)) }
        FREEBIE.findAll(full).firstOrNull()?.let { out += Offer(DealKind.FREEBIE, it.range.first, titleCase(it.value), inSubject = inSubj(it.range.first)) }
        SALE.findAll(full).firstOrNull()?.let { out += Offer(DealKind.SALE, it.range.first, titleCase(it.value), inSubject = inSubj(it.range.first)) }
        // The same offer is often matched by two patterns ("save 20% off"); keep one per kind+value nearby.
        val deduped = ArrayList<Offer>()
        for (o in out.sortedBy { it.position }) {
            if (deduped.none { it.kind == o.kind && it.percent == o.percent && it.amount == o.amount && kotlin.math.abs(it.position - o.position) < 20 }) deduped += o
        }
        return deduped
    }

    private fun rank(o: Offer): Int = when (o.kind) {
        DealKind.GIFT_CARD -> 6
        DealKind.PERCENT_OFF, DealKind.AMOUNT_OFF -> 5
        DealKind.BOGO -> 4
        DealKind.FREEBIE -> 3
        DealKind.FREE_SHIPPING -> 2
        DealKind.SALE -> 1
        else -> 0
    }

    private fun value(o: Offer): Double = o.percent ?: o.amount?.div(5.0) ?: 0.0

    private fun confidence(kind: DealKind, hasOffer: Boolean, hasExpiry: Boolean, exclusivity: Int, promotional: Boolean, inSubject: Boolean): Double {
        var c = when (kind) {
            DealKind.COUPON -> if (hasOffer) 0.85 else 0.7
            DealKind.GIFT_CARD -> 0.75
            DealKind.PERCENT_OFF, DealKind.AMOUNT_OFF -> 0.6
            DealKind.BOGO -> 0.55
            DealKind.FREEBIE -> 0.5
            DealKind.FREE_SHIPPING -> 0.4
            DealKind.SALE -> 0.35
            DealKind.OTHER -> 0.3
        }
        if (hasExpiry) c += 0.05
        if (inSubject) c += 0.05
        if (exclusivity >= 60) c += 0.05
        if (!promotional) c -= 0.2
        return c.coerceIn(0.05, 0.99)
    }

    private fun sentenceAround(full: String, pos: Int): String {
        val start = full.lastIndexOf('\n', (pos - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val end = full.indexOf('\n', pos).let { if (it < 0) full.length else it }
        var line = full.substring(start, end).trim()
        if (line.length < 25) {
            // Very short line (e.g. just the code) - include the neighbouring lines for context.
            val s2 = full.lastIndexOf('\n', (start - 2).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
            val e2 = full.indexOf('\n', end + 1).let { if (it < 0) full.length else it }
            line = full.substring(s2, e2).replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        }
        return if (line.length > 220) line.take(217).trimEnd() + "…" else line
    }

    private fun parseAmount(s: String): Double? = s.replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 && it < 10_000 }

    private fun currency(sym: String): String? = when (sym.uppercase()) {
        "A$", "AU$", "AUD" -> "AUD"; "NZ$", "NZD" -> "NZD"; "C$", "CA$", "CAD" -> "CAD"; "US$", "USD" -> "USD"
        "€", "EUR" -> "EUR"; "£", "GBP" -> "GBP"; "$" -> "$"; else -> null
    }

    private fun fmt(d: Double): String = if (d == Math.floor(d)) d.toLong().toString() else String.format(java.util.Locale.ROOT, "%.2f", d)

    private fun titleCase(s: String): String = s.trim().replace(Regex("\\s+"), " ").replaceFirstChar { it.uppercase() }
}

/** Scores how likely an offer is reserved for mailing-list subscribers rather than public. */
object Exclusivity {
    data class Result(val score: Int, val reasons: List<String>) {
        val isExclusive get() = score >= THRESHOLD
        val reason get() = reasons.take(3).joinToString("; ")

        fun withCode(code: String): Result {
            var s = score + 25
            val r = reasons.toMutableList().apply { add("code sent by email") }
            if (looksPersonal(code)) { s += 15; r.add(0, "code looks personalised") }
            return Result(s.coerceIn(0, 100), r)
        }
    }

    const val THRESHOLD = 40

    private class Signal(val weight: Int, val reason: String, val pattern: Regex)

    private fun sig(w: Int, reason: String, p: String) = Signal(w, reason, Regex("(?i)$p"))

    private val SIGNALS = listOf(
        sig(40, "subscribers only", "\\b(subscribers?|members?|insiders?|newsletter|list)[- ]only\\b|\\bonly\\s+(for|to)\\s+(our\\s+)?(email\\s+)?(subscribers|members|insiders|you)\\b"),
        sig(40, "exclusive to subscribers", "\\bexclusive(ly)?\\s+(to|for)\\s+(you|our\\s+(email\\s+|newsletter\\s+)?(subscribers|members|insiders|community|list|vips?)|subscribers|members|email\\s+subscribers)\\b"),
        sig(40, "email exclusive", "\\b(email|newsletter|inbox|subscriber)[- ](exclusive|only|offer|special)\\b"),
        sig(40, "not publicly available", "\\bnot\\s+(available\\s+)?(in[- ]stores?|elsewhere|to\\s+the\\s+public|publicly|on\\s+our\\s+(site|website))\\b|\\bwon'?t\\s+find\\s+(this|it)\\s+anywhere\\b"),
        sig(40, "personal code", "\\byour\\s+(own\\s+)?(exclusive|personal|unique|private|special|one[- ]time|single[- ]use)\\s+(code|offer|discount|voucher|coupon)\\b|\\bunique\\s+code\\b"),
        sig(35, "single-use code", "\\b(single|one)[- ]time[- ]use\\b|\\bsingle[- ]use\\b|\\bcan\\s+only\\s+be\\s+used\\s+once\\b"),
        sig(35, "just for you", "\\bjust\\s+for\\s+(you|being\\s+(a\\s+)?(subscriber|member|on\\s+our\\s+list))\\b|\\bbecause\\s+you('re| are)\\s+(on\\s+our\\s+list|a\\s+(subscriber|member|vip))\\b"),
        sig(30, "welcome offer", "\\b(thanks?|thank\\s+you)\\s+for\\s+(signing\\s+up|subscribing|joining)\\b|\\bwelcome\\s+(gift|offer|discount|code|treat|reward)\\b|\\bas\\s+a\\s+welcome\\b"),
        sig(30, "birthday treat", "\\bbirthday\\s+(gift|treat|offer|discount|reward|present)\\b|\\bhappy\\s+birthday\\b"),
        sig(25, "VIP / insider access", "\\bvip\\b|\\binsiders?\\b|\\binner\\s+circle\\b"),
        sig(25, "early access", "\\bearly\\s+access\\b|\\bbefore\\s+(anyone|everyone)\\s+else\\b|\\bsneak\\s+peek\\b|\\bpre-?sale\\b"),
        sig(25, "private sale", "\\b(private|secret|members?'?|friends\\s*(&|and)\\s*family)\\s+(sale|event|offer)\\b"),
        sig(25, "you've unlocked", "\\byou('ve| have)\\s+(been\\s+selected|unlocked|earned|been\\s+gifted|received)\\b|\\b(unlock|claim)\\s+your\\b"),
        sig(20, "loyalty reward", "\\b(loyalty|rewards?\\s+members?|points\\s+balance|thank[- ]you\\s+(gift|offer))\\b|\\bas\\s+a\\s+(thank\\s+you|valued|loyal)\\b"),
        sig(10, "mentions exclusive", "\\bexclusive\\b"),
        sig(10, "invitation", "\\byou('re| are)\\s+invited\\b|\\binvitation\\b"),
        sig(-30, "no code needed (public sale)", "\\bno\\s+(promo\\s+)?code\\s+(needed|required|necessary)\\b|\\bprices?\\s+as\\s+marked\\b|\\bdiscount\\s+applied\\s+(automatically|at\\s+checkout)\\b"),
        sig(-20, "sitewide public sale", "\\b(site|store)[- ]?wide\\b|\\bin[- ]stores?\\s+(and|&)\\s+online\\b|\\beveryone\\b"),
        sig(-10, "seasonal public event", "\\b(black\\s+friday|cyber\\s+monday|boxing\\s+day|click\\s+frenzy|end\\s+of\\s+(financial\\s+)?year|eofy)\\b"),
    )

    fun score(text: String): Result {
        var s = 0
        val reasons = ArrayList<String>()
        for (sig in SIGNALS) {
            if (sig.pattern.containsMatchIn(text)) {
                s += sig.weight
                if (sig.weight > 0) reasons += sig.reason else reasons += "−${sig.reason}"
            }
        }
        reasons.sortBy { r -> if (r.startsWith("−")) 1 else 0 }
        return Result(s.coerceIn(0, 100), reasons)
    }

    fun looksPersonal(code: String): Boolean {
        val letters = code.count { it.isLetter() }
        val digits = code.count { it.isDigit() }
        if (code.length < 8 || letters < 2 || digits < 2) return false
        // Generic campaign codes look like WELCOME15 / SAVE20 / BF2025: a word then a short number.
        if (Regex("^[A-Z]+[-_]?\\d{1,4}$").matches(code) || Regex("^\\d{1,4}[A-Z]+$").matches(code)) return false
        return true
    }
}
