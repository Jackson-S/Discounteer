package com.discounteer.extract

import java.time.Instant
import java.time.ZoneId

enum class DealKind(val db: String) {
    COUPON("coupon"), PERCENT_OFF("percent_off"), AMOUNT_OFF("amount_off"), GIFT_CARD("gift_card"),
    FREE_SHIPPING("free_shipping"), BOGO("bogo"), FREEBIE("freebie"), SALE("sale"), OTHER("other");

    companion object {
        fun fromDb(s: String): DealKind = entries.firstOrNull { it.db == s } ?: OTHER
    }
}

data class EmailInput(
    val subject: String,
    val fromAddress: String,
    val fromName: String,
    val text: String?,
    val html: String?,
    val receivedAt: Instant,
    val zone: ZoneId,
    val listUnsubscribe: String? = null,
    val listId: String? = null,
)

data class DealCandidate(
    val kind: DealKind,
    val title: String,
    val description: String,
    val code: String? = null,
    val percentOff: Double? = null,
    val amountOff: Double? = null,
    val currency: String? = null,
    val url: String? = null,
    val expiresAt: Instant? = null,
    val isExclusive: Boolean,
    val exclusivityScore: Int,
    val exclusivityReason: String,
    val confidence: Double,
)

data class Extraction(
    val isPromotional: Boolean,
    val isConfirmation: Boolean,
    val isTransactional: Boolean,
    val deals: List<DealCandidate>,
    val content: ParsedContent,
)
