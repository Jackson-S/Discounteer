package com.discounteer.repo

import java.time.Instant
import java.time.ZoneId

data class User(
    val id: Long,
    val email: String,
    val passwordHash: String,
    val displayName: String,
    val isAdmin: Boolean,
    val timezone: String,
    val engagementEnabled: Boolean,
    val clickProbability: Double,
    val autoConfirm: Boolean,
    val rescueSpam: Boolean,
    val retentionDays: Int,
    val createdAt: Instant,
) {
    val zone: ZoneId get() = runCatching { ZoneId.of(timezone) }.getOrDefault(ZoneId.of("UTC"))
}

enum class Security(val db: String) {
    SSL("ssl"), STARTTLS("starttls"), NONE("none");

    companion object {
        fun of(s: String?): Security = entries.firstOrNull { it.db == s?.lowercase() } ?: SSL
    }
}

data class MailAccount(
    val id: Long,
    val userId: Long,
    val label: String,
    val imapHost: String,
    val imapPort: Int,
    val imapSecurity: Security,
    val imapUsername: String,
    val imapPasswordEnc: ByteArray,
    val inboxFolder: String,
    val spamFolder: String?,
    val smtpHost: String?,
    val smtpPort: Int?,
    val smtpSecurity: Security?,
    val smtpUsername: String?,
    val smtpPasswordEnc: ByteArray?,
    val smtpFrom: String?,
    val enabled: Boolean,
    val initialSyncDays: Int,
    val lastPolledAt: Instant?,
    val lastError: String?,
    /** "password", "oauth_google" or "oauth_microsoft". For OAuth accounts imapPasswordEnc holds the refresh token. */
    val authType: String = "password",
    val oauthAccessEnc: ByteArray? = null,
    val oauthExpiresAt: Instant? = null,
) {
    val hasSmtp: Boolean get() = !smtpHost.isNullOrBlank() && smtpPort != null
    val isOAuth: Boolean get() = authType != "password"
}

data class Sender(
    val id: Long,
    val userId: Long,
    val address: String,
    val domain: String,
    val displayName: String,
    val engagementEnabled: Boolean,
    val muted: Boolean,
    val emailCount: Int,
    val firstSeenAt: Instant,
    val lastSeenAt: Instant,
)

data class EmailRecord(
    val id: Long,
    val userId: Long,
    val accountId: Long,
    val senderId: Long?,
    val messageId: String,
    val folder: String,
    val uid: Long,
    val subject: String,
    val fromAddress: String,
    val fromName: String,
    val receivedAt: Instant,
    val listId: String?,
    val listUnsubscribe: String?,
    val textBody: String?,
    val htmlBody: String?,
    val isPromotional: Boolean,
    val isConfirmation: Boolean,
    val inSpam: Boolean,
    val rescuedFromSpam: Boolean,
    val llmAt: Instant?,
    val llmError: String?,
    val isRead: Boolean,
)

data class Deal(
    val id: Long,
    val userId: Long,
    val emailId: Long,
    val senderId: Long?,
    val kind: String,
    val title: String,
    val description: String,
    val code: String?,
    val percentOff: Double?,
    val amountOff: Double?,
    val currency: String?,
    val url: String?,
    val expiresAt: Instant?,
    val isExclusive: Boolean,
    val exclusivityScore: Int,
    val exclusivityReason: String,
    val confidence: Double,
    val source: String,
    val status: String,
    val roundupSentAt: Instant?,
    val createdAt: Instant,
    // joined
    val senderName: String = "",
    val senderAddress: String = "",
    val emailSubject: String = "",
    val receivedAt: Instant? = null,
    /** jev's P(subscriber-only), once checked. */
    val jevExclusive: Double? = null,
    val jevAt: Instant? = null,
)

data class EngagementTask(
    val id: Long,
    val userId: Long,
    val emailId: Long,
    val kind: String,
    val url: String?,
    val scheduledAt: Instant,
    val status: String,
    val attempts: Int,
    val httpStatus: Int?,
    val result: String?,
    val completedAt: Instant?,
)

data class RoundupSettings(
    val userId: Long,
    val enabled: Boolean = false,
    val frequency: String = "daily",
    val intervalHours: Int = 6,
    val hourOfDay: Int = 8,
    val dayOfWeek: Int = 1,
    val dayOfMonth: Int = 1,
    val toAddress: String = "",
    val sendAccountId: Long? = null,
    val exclusiveOnly: Boolean = true,
    val minConfidence: Double = 0.5,
    val includeExpiring: Boolean = true,
    val sendEmpty: Boolean = false,
    val lastSentAt: Instant? = null,
    val nextRunAt: Instant? = null,
    /** For frequency "custom": ISO weekdays (1 = Monday) and times of day. */
    val customDays: List<Int> = listOf(1, 2, 3, 4, 5),
    val customTimes: List<java.time.LocalTime> = listOf(java.time.LocalTime.of(7, 0)),
    val includeOzbargain: Boolean = true,
)
