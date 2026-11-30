package com.discounteer.web

import com.discounteer.repo.Deal
import com.discounteer.repo.EmailSummary
import com.discounteer.repo.EngagementTask
import com.discounteer.repo.MailAccount
import com.discounteer.repo.RoundupSettings
import com.discounteer.repo.SenderRepo
import com.discounteer.repo.User
import kotlinx.serialization.Serializable
import java.time.Instant

private fun Instant?.iso(): String? = this?.toString()

@Serializable data class ErrorDto(val error: String)
@Serializable data class OkDto(val ok: Boolean = true, val message: String? = null)

@Serializable data class UserDto(
    val id: Long, val email: String, val displayName: String, val isAdmin: Boolean, val timezone: String,
    val engagementEnabled: Boolean, val clickProbability: Double, val autoConfirm: Boolean, val rescueSpam: Boolean,
    val retentionDays: Int, val createdAt: String,
)
fun User.dto() = UserDto(id, email, displayName, isAdmin, timezone, engagementEnabled, clickProbability, autoConfirm, rescueSpam, retentionDays, createdAt.toString())

@Serializable data class AuthStateDto(val hasUsers: Boolean, val registrationOpen: Boolean, val user: UserDto? = null)
@Serializable data class LoginDto(val email: String, val password: String)
@Serializable data class RegisterDto(val email: String, val password: String, val displayName: String = "", val timezone: String = "UTC")
@Serializable data class ProfileDto(
    val displayName: String, val timezone: String, val engagementEnabled: Boolean, val clickProbability: Double,
    val autoConfirm: Boolean, val rescueSpam: Boolean, val retentionDays: Int, val applyEngagementToAllSenders: Boolean = false,
)
@Serializable data class PasswordDto(val current: String, val new: String)

@Serializable data class DealDto(
    val id: Long, val emailId: Long, val senderId: Long?, val kind: String, val title: String, val description: String,
    val code: String?, val percentOff: Double?, val amountOff: Double?, val currency: String?, val url: String?,
    val expiresAt: String?, val isExclusive: Boolean, val exclusivityScore: Int, val exclusivityReason: String,
    val confidence: Double, val source: String, val status: String, val roundupSentAt: String?, val createdAt: String,
    val senderName: String, val senderAddress: String, val emailSubject: String, val receivedAt: String?,
    val jevExclusive: Double? = null,
)
fun Deal.dto() = DealDto(
    id, emailId, senderId, kind, title, description, code, percentOff, amountOff, currency, url, expiresAt.iso(), isExclusive,
    exclusivityScore, exclusivityReason, confidence, source, status, roundupSentAt.iso(), createdAt.toString(), senderName,
    senderAddress, emailSubject, receivedAt.iso(), jevExclusive,
)
@Serializable data class PageDto<T>(val items: List<T>, val total: Int)
@Serializable data class DealStatusDto(val status: String)

@Serializable data class EmailSummaryDto(
    val id: Long, val subject: String, val fromAddress: String, val fromName: String, val senderName: String, val senderId: Long?,
    val receivedAt: String, val isPromotional: Boolean, val isConfirmation: Boolean, val inSpam: Boolean, val rescuedFromSpam: Boolean,
    val isRead: Boolean, val dealCount: Int, val exclusiveCount: Int, val opened: Boolean, val clicks: Int, val llmProcessed: Boolean,
)
fun EmailSummary.dto() = EmailSummaryDto(
    email.id, email.subject, email.fromAddress, email.fromName, senderName, email.senderId, email.receivedAt.toString(),
    email.isPromotional, email.isConfirmation, email.inSpam, email.rescuedFromSpam, email.isRead, dealCount, exclusiveCount,
    opened, clicks, email.llmAt != null,
)

@Serializable data class TaskDto(
    val id: Long, val kind: String, val url: String?, val scheduledAt: String, val status: String, val attempts: Int,
    val httpStatus: Int?, val result: String?, val completedAt: String?,
)
fun EngagementTask.dto() = TaskDto(id, kind, url, scheduledAt.toString(), status, attempts, httpStatus, result, completedAt.iso())

@Serializable data class EmailDetailDto(
    val summary: EmailSummaryDto, val html: String?, val text: String?, val listUnsubscribe: String?, val listId: String?,
    val llmAt: String?, val llmError: String?, val deals: List<DealDto>, val tasks: List<TaskDto>,
)

@Serializable data class SenderDto(
    val id: Long, val address: String, val domain: String, val displayName: String, val engagementEnabled: Boolean,
    val muted: Boolean, val emailCount: Int, val dealCount: Int, val activeDeals: Int, val opens: Int, val clicks: Int,
    val firstSeenAt: String, val lastSeenAt: String,
)
fun SenderRepo.SenderStats.dto() = SenderDto(
    sender.id, sender.address, sender.domain, sender.displayName, sender.engagementEnabled, sender.muted, sender.emailCount,
    dealCount, activeDeals, opens, clicks, sender.firstSeenAt.toString(), sender.lastSeenAt.toString(),
)
@Serializable data class SenderPatchDto(val engagementEnabled: Boolean? = null, val muted: Boolean? = null)

@Serializable data class AccountDto(
    val id: Long, val label: String, val imapHost: String, val imapPort: Int, val imapSecurity: String, val imapUsername: String,
    val inboxFolder: String, val spamFolder: String?, val smtpHost: String?, val smtpPort: Int?, val smtpSecurity: String?,
    val smtpUsername: String?, val smtpFrom: String?, val smtpHasOwnPassword: Boolean, val enabled: Boolean,
    val initialSyncDays: Int, val lastPolledAt: String?, val lastError: String?, val authType: String,
)
fun MailAccount.dto() = AccountDto(
    id, label, imapHost, imapPort, imapSecurity.db, imapUsername, inboxFolder, spamFolder, smtpHost, smtpPort, smtpSecurity?.db,
    smtpUsername, smtpFrom, smtpPasswordEnc != null, enabled, initialSyncDays, lastPolledAt.iso(), lastError, authType,
)
@Serializable data class AccountInputDto(
    val id: Long? = null,
    val label: String = "",
    val imapHost: String,
    val imapPort: Int = 993,
    val imapSecurity: String = "ssl",
    val imapUsername: String,
    val imapPassword: String? = null,
    val inboxFolder: String = "INBOX",
    val spamFolder: String? = null,
    val smtpHost: String? = null,
    val smtpPort: Int? = null,
    val smtpSecurity: String? = null,
    val smtpUsername: String? = null,
    val smtpPassword: String? = null,
    val smtpFrom: String? = null,
    val enabled: Boolean = true,
    val initialSyncDays: Int = 14,
)
@Serializable data class AccountTestDto(
    val imapOk: Boolean, val imapError: String? = null, val folders: List<String> = emptyList(), val detectedSpamFolder: String? = null,
    val smtpOk: Boolean? = null, val smtpError: String? = null,
)
@Serializable data class PollResultDto(val fetched: Int, val newEmails: Int, val newDeals: Int, val rescued: Int, val markedRead: Int)

@Serializable data class RoundupDto(
    val enabled: Boolean, val frequency: String, val intervalHours: Int, val hourOfDay: Int, val dayOfWeek: Int, val dayOfMonth: Int,
    val toAddress: String, val sendAccountId: Long?, val exclusiveOnly: Boolean, val minConfidence: Double,
    val includeExpiring: Boolean, val sendEmpty: Boolean, val lastSentAt: String? = null, val nextRunAt: String? = null,
    val description: String? = null,
    val customDays: List<Int> = listOf(1, 2, 3, 4, 5),
    val customTimes: List<String> = listOf("07:00"),
    val includeOzbargain: Boolean = true,
)
fun RoundupSettings.dto(description: String) = RoundupDto(
    enabled, frequency, intervalHours, hourOfDay, dayOfWeek, dayOfMonth, toAddress, sendAccountId, exclusiveOnly, minConfidence,
    includeExpiring, sendEmpty, lastSentAt.iso(), nextRunAt.iso(), description, customDays.sorted(),
    customTimes.sorted().map { it.toString() }, includeOzbargain,
)
@Serializable data class RoundupLogDto(val sentAt: String, val dealCount: Int, val status: String, val error: String?)
@Serializable data class RoundupPageDto(val settings: RoundupDto, val log: List<RoundupLogDto>)
@Serializable data class RoundupPreviewDto(val subject: String, val html: String, val dealCount: Int)

@Serializable data class StatsDto(
    val activeDeals: Int, val exclusiveDeals: Int, val expiringSoon: Int, val usedDeals: Int, val activeCodes: Int,
    val opens: Int, val clicks: Int, val pendingEngagement: Int, val rescued: Int, val accounts: Int, val lastPolledAt: String?,
    val accountErrors: List<String>,
)

@Serializable data class AdminUserInputDto(val email: String, val password: String, val displayName: String = "", val isAdmin: Boolean = false)
@Serializable data class AdminUserPatchDto(val isAdmin: Boolean)
@Serializable data class LlmSettingsDto(
    val enabled: Boolean, val baseUrl: String, val model: String, val apiKeySet: Boolean = false, val apiKey: String? = null,
    val backfillDays: Int = 30, val timeoutSeconds: Int = 120, val maxChars: Int = 8000,
)
@Serializable data class LlmStatusDto(
    val enabled: Boolean, val available: Boolean, val lastCheckAt: String?, val lastError: String?, val processedTotal: Long,
    val lastProcessedAt: String?, val pending: Int,
)
@Serializable data class OAuthClientDto(
    val provider: String, val name: String = "", val clientId: String = "", val secretSet: Boolean = false,
    val clientSecret: String? = null, val redirectUri: String = "", val tenant: String? = null,
)
@Serializable data class AdminSettingsDto(
    val registrationOpen: Boolean, val llm: LlmSettingsDto, val llmStatus: LlmStatusDto? = null,
    val oauth: List<OAuthClientDto> = emptyList(),
    val jev: JevSettingsDto = JevSettingsDto(),
    val jevStatus: JevStatusDto? = null,
    val ozbargain: OzbSettingsDto = OzbSettingsDto(),
)
@Serializable data class JevSettingsDto(
    val enabled: Boolean = false, val baseUrl: String = "http://host.docker.internal:8017", val model: String = "jev-latest",
    val apiKeySet: Boolean = false, val apiKey: String? = null, val backfillDays: Int = 30, val threshold: Double = 0.5,
)
@Serializable data class JevStatusDto(
    val enabled: Boolean, val available: Boolean, val lastCheckAt: String?, val lastError: String?, val checkedTotal: Long, val pending: Int,
)
@Serializable data class JevTestDto(val ok: Boolean, val error: String? = null, val sample: Double? = null)
@Serializable data class OAuthProviderDto(val id: String, val name: String, val configured: Boolean)
@Serializable data class OAuthStartDto(val accountId: Long? = null)
@Serializable data class OAuthUrlDto(val url: String)
@Serializable data class LlmTestDto(val ok: Boolean, val models: List<String> = emptyList(), val error: String? = null)
@Serializable data class HealthDto(val status: String, val version: String)

// ---------- OzBargain ----------
@Serializable data class OzbItemDto(
    val id: Long, val title: String, val link: String, val merchantUrl: String?, val merchantHost: String?, val store: String?,
    val price: String?, val summary: String, val image: String?, val tags: List<String>, val votes: Int, val comments: Int,
    val expiresAt: String?, val publishedAt: String,
)
fun com.discounteer.ozb.OzbItem.dto() = OzbItemDto(
    id, title, link, merchantUrl, merchantHost, store, price, summary, image,
    tags.filter { it.kind != "cat" && it.kind != "event" }.map { it.name }.distinct(), netVotes, comments, expiresAt?.toString(), publishedAt.toString(),
)
@Serializable data class OzbMatchDto(val item: OzbItemDto, val watchId: Long, val watchName: String, val matchedAt: String, val status: String)
@Serializable data class OzbWatchDto(
    val id: Long = 0, val name: String, val keywords: String = "", val sites: String = "", val tags: String = "", val exclude: String = "",
    val minVotes: Int = 0, val inRoundup: Boolean = true, val enabled: Boolean = true, val activeMatches: Int = 0,
)
fun com.discounteer.ozb.OzbWatch.dto(count: Int) = OzbWatchDto(
    id, name, keywords.joinToString("\n"), sites.joinToString("\n"), tags.joinToString("\n"), exclude.joinToString("\n"),
    minVotes, inRoundup, enabled, count,
)
@Serializable data class OzbStatusDto(
    val lastFetchAt: String?, val lastError: String?, val items: Int, val feeds: List<String>, val intervalMinutes: Int,
)
@Serializable data class OzbMatchStatusDto(val status: String)
@Serializable data class OzbSettingsDto(
    val feeds: List<String> = emptyList(), val intervalMinutes: Int = 10, val alwaysCollect: Boolean = false, val retentionDays: Int = 60,
)
@Serializable data class OzbHistoryDto(val feedsChecked: Int, val itemsFound: Int, val newMatches: Int, val feeds: List<String>, val unresolved: List<String>)
