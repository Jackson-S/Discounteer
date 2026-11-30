package com.discounteer.repo

import com.discounteer.db.Db
import com.discounteer.db.Row
import com.discounteer.db.Tx
import com.discounteer.extract.DealCandidate
import java.time.Instant

private fun Row.toUser() = User(
    id = long("id"), email = str("email"), passwordHash = str("password_hash"), displayName = str("display_name"),
    isAdmin = bool("is_admin"), timezone = str("timezone"), engagementEnabled = bool("engagement_enabled"),
    clickProbability = double("click_probability"), autoConfirm = bool("auto_confirm"), rescueSpam = bool("rescue_spam"),
    retentionDays = int("retention_days"), createdAt = instant("created_at"),
)

class UserRepo(private val db: Db) {
    fun count(): Long = db.one("SELECT count(*) AS n FROM users") { it.long("n") } ?: 0

    fun create(email: String, passwordHash: String, displayName: String, isAdmin: Boolean, timezone: String): User = db.tx {
        one(
            "INSERT INTO users (email, password_hash, display_name, is_admin, timezone) VALUES (?, ?, ?, ?, ?) RETURNING *",
            email.trim(), passwordHash, displayName.trim(), isAdmin, timezone,
        ) { it.toUser() }!!.also { u -> update("INSERT INTO roundup_settings (user_id, to_address) VALUES (?, ?)", u.id, u.email) }
    }

    fun byId(id: Long): User? = db.one("SELECT * FROM users WHERE id = ?", id) { it.toUser() }
    fun byEmail(email: String): User? = db.one("SELECT * FROM users WHERE lower(email) = lower(?)", email.trim()) { it.toUser() }
    fun list(): List<User> = db.query("SELECT * FROM users ORDER BY id") { it.toUser() }

    fun updateProfile(u: User) = db.update(
        """UPDATE users SET display_name = ?, timezone = ?, engagement_enabled = ?, click_probability = ?, auto_confirm = ?,
           rescue_spam = ?, retention_days = ? WHERE id = ?""",
        u.displayName, u.timezone, u.engagementEnabled, u.clickProbability.toFloat(), u.autoConfirm, u.rescueSpam, u.retentionDays, u.id,
    )

    fun updatePassword(id: Long, hash: String) = db.update("UPDATE users SET password_hash = ? WHERE id = ?", hash, id)
    fun setAdmin(id: Long, admin: Boolean) = db.update("UPDATE users SET is_admin = ? WHERE id = ?", admin, id)
    fun delete(id: Long) = db.update("DELETE FROM users WHERE id = ?", id)
    fun adminCount(): Long = db.one("SELECT count(*) AS n FROM users WHERE is_admin") { it.long("n") } ?: 0
}

class SessionRepo(private val db: Db) {
    fun create(userId: Long, tokenHash: ByteArray, expiresAt: Instant) =
        db.update("INSERT INTO sessions (token_hash, user_id, expires_at) VALUES (?, ?, ?)", tokenHash, userId, expiresAt)

    fun userFor(tokenHash: ByteArray): User? = db.one(
        "SELECT u.* FROM sessions s JOIN users u ON u.id = s.user_id WHERE s.token_hash = ? AND s.expires_at > now()", tokenHash,
    ) { it.toUser() }

    fun delete(tokenHash: ByteArray) = db.update("DELETE FROM sessions WHERE token_hash = ?", tokenHash)
    fun deleteForUser(userId: Long) = db.update("DELETE FROM sessions WHERE user_id = ?", userId)
    fun deleteExpired() = db.update("DELETE FROM sessions WHERE expires_at < now()")
}

class OAuthStateRepo(private val db: Db) {
    data class State(val state: String, val userId: Long, val provider: String, val codeVerifier: String, val accountId: Long?)

    fun save(s: State, expiresAt: Instant) {
        db.update("DELETE FROM oauth_states WHERE expires_at < now()")
        db.update(
            "INSERT INTO oauth_states (state, user_id, provider, code_verifier, account_id, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
            s.state, s.userId, s.provider, s.codeVerifier, s.accountId, expiresAt,
        )
    }

    /** Returns and deletes the state (single use) if it exists and hasn't expired. */
    fun consume(state: String): State? = db.one(
        "DELETE FROM oauth_states WHERE state = ? AND expires_at > now() RETURNING *", state,
    ) { State(it.str("state"), it.long("user_id"), it.str("provider"), it.str("code_verifier"), it.longOrNull("account_id")) }
}

class SettingsRepo(private val db: Db) {
    fun get(key: String): String? = db.one("SELECT value FROM app_settings WHERE key = ?", key) { it.str("value") }
    fun set(key: String, value: String) = db.update(
        "INSERT INTO app_settings (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value", key, value,
    )
    fun all(): Map<String, String> = db.query("SELECT key, value FROM app_settings") { it.str("key") to it.str("value") }.toMap()
}

private fun Row.toAccount() = MailAccount(
    id = long("id"), userId = long("user_id"), label = str("label"), imapHost = str("imap_host"), imapPort = int("imap_port"),
    imapSecurity = Security.of(str("imap_security")), imapUsername = str("imap_username"), imapPasswordEnc = bytes("imap_password_enc")!!,
    inboxFolder = str("inbox_folder"), spamFolder = strOrNull("spam_folder"), smtpHost = strOrNull("smtp_host"),
    smtpPort = intOrNull("smtp_port"), smtpSecurity = strOrNull("smtp_security")?.let { Security.of(it) },
    smtpUsername = strOrNull("smtp_username"), smtpPasswordEnc = bytes("smtp_password_enc"), smtpFrom = strOrNull("smtp_from"),
    enabled = bool("enabled"), initialSyncDays = int("initial_sync_days"), lastPolledAt = instantOrNull("last_polled_at"),
    lastError = strOrNull("last_error"), authType = str("auth_type"), oauthAccessEnc = bytes("oauth_access_enc"),
    oauthExpiresAt = instantOrNull("oauth_expires_at"),
)

class AccountRepo(private val db: Db) {
    fun list(userId: Long) = db.query("SELECT * FROM mail_accounts WHERE user_id = ? ORDER BY id", userId) { it.toAccount() }
    fun listEnabled() = db.query("SELECT * FROM mail_accounts WHERE enabled ORDER BY id") { it.toAccount() }
    fun byId(id: Long) = db.one("SELECT * FROM mail_accounts WHERE id = ?", id) { it.toAccount() }
    fun byIdForUser(id: Long, userId: Long) = db.one("SELECT * FROM mail_accounts WHERE id = ? AND user_id = ?", id, userId) { it.toAccount() }

    fun create(a: MailAccount): Long = db.insert(
        """INSERT INTO mail_accounts (user_id, label, imap_host, imap_port, imap_security, imap_username, imap_password_enc,
             inbox_folder, spam_folder, smtp_host, smtp_port, smtp_security, smtp_username, smtp_password_enc, smtp_from,
             enabled, initial_sync_days, auth_type, oauth_access_enc, oauth_expires_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
        a.userId, a.label, a.imapHost, a.imapPort, a.imapSecurity.db, a.imapUsername, a.imapPasswordEnc, a.inboxFolder,
        a.spamFolder, a.smtpHost, a.smtpPort, a.smtpSecurity?.db, a.smtpUsername, a.smtpPasswordEnc, a.smtpFrom, a.enabled,
        a.initialSyncDays, a.authType, a.oauthAccessEnc, a.oauthExpiresAt,
    )

    /** Stores fresh OAuth tokens. [refreshEnc] null keeps the existing refresh token. Clears the last error. */
    fun saveTokens(id: Long, refreshEnc: ByteArray?, accessEnc: ByteArray, expiresAt: Instant) = db.update(
        """UPDATE mail_accounts SET imap_password_enc = COALESCE(?, imap_password_enc), oauth_access_enc = ?,
             oauth_expires_at = ?, last_error = NULL WHERE id = ?""",
        refreshEnc, accessEnc, expiresAt, id,
    )

    fun byUsername(userId: Long, username: String) =
        db.one("SELECT * FROM mail_accounts WHERE user_id = ? AND lower(imap_username) = lower(?) ORDER BY id LIMIT 1", userId, username) { it.toAccount() }

    fun update(a: MailAccount) = db.update(
        """UPDATE mail_accounts SET label = ?, imap_host = ?, imap_port = ?, imap_security = ?, imap_username = ?,
             imap_password_enc = ?, inbox_folder = ?, spam_folder = ?, smtp_host = ?, smtp_port = ?, smtp_security = ?,
             smtp_username = ?, smtp_password_enc = ?, smtp_from = ?, enabled = ?, initial_sync_days = ?, auth_type = ?
           WHERE id = ? AND user_id = ?""",
        a.label, a.imapHost, a.imapPort, a.imapSecurity.db, a.imapUsername, a.imapPasswordEnc, a.inboxFolder, a.spamFolder,
        a.smtpHost, a.smtpPort, a.smtpSecurity?.db, a.smtpUsername, a.smtpPasswordEnc, a.smtpFrom, a.enabled, a.initialSyncDays,
        a.authType, a.id, a.userId,
    )

    fun delete(id: Long, userId: Long) = db.update("DELETE FROM mail_accounts WHERE id = ? AND user_id = ?", id, userId)

    fun markPolled(id: Long, error: String?) =
        db.update("UPDATE mail_accounts SET last_polled_at = now(), last_error = ? WHERE id = ?", error?.take(500), id)

    data class FolderState(val uidValidity: Long, val lastUid: Long)

    fun folderState(accountId: Long, folder: String): FolderState? = db.one(
        "SELECT uidvalidity, last_uid FROM mail_folder_state WHERE account_id = ? AND folder = ?", accountId, folder,
    ) { FolderState(it.long("uidvalidity"), it.long("last_uid")) }

    fun saveFolderState(accountId: Long, folder: String, s: FolderState) = db.update(
        """INSERT INTO mail_folder_state (account_id, folder, uidvalidity, last_uid) VALUES (?, ?, ?, ?)
           ON CONFLICT (account_id, folder) DO UPDATE SET uidvalidity = EXCLUDED.uidvalidity, last_uid = EXCLUDED.last_uid""",
        accountId, folder, s.uidValidity, s.lastUid,
    )
}

private fun Row.toSender() = Sender(
    id = long("id"), userId = long("user_id"), address = str("address"), domain = str("domain"), displayName = str("display_name"),
    engagementEnabled = bool("engagement_enabled"), muted = bool("muted"), emailCount = int("email_count"),
    firstSeenAt = instant("first_seen_at"), lastSeenAt = instant("last_seen_at"),
)

class SenderRepo(private val db: Db) {
    fun upsert(tx: Tx, userId: Long, address: String, name: String, defaultEngagement: Boolean): Sender {
        val addr = address.lowercase().trim()
        val domain = addr.substringAfter('@', "")
        return tx.one(
            """INSERT INTO senders (user_id, address, domain, display_name, engagement_enabled, email_count)
               VALUES (?, ?, ?, ?, ?, 1)
               ON CONFLICT (user_id, address) DO UPDATE SET
                 last_seen_at = now(),
                 email_count = senders.email_count + 1,
                 display_name = CASE WHEN EXCLUDED.display_name <> '' THEN EXCLUDED.display_name ELSE senders.display_name END
               RETURNING *""",
            userId, addr, domain, name.trim(), defaultEngagement,
        ) { it.toSender() }!!
    }

    fun byId(id: Long) = db.one("SELECT * FROM senders WHERE id = ?", id) { it.toSender() }

    data class SenderStats(val sender: Sender, val dealCount: Int, val activeDeals: Int, val opens: Int, val clicks: Int)

    fun listWithStats(userId: Long): List<SenderStats> = db.query(
        """SELECT s.*,
             (SELECT count(*) FROM deals d WHERE d.sender_id = s.id) AS deal_count,
             (SELECT count(*) FROM deals d WHERE d.sender_id = s.id AND d.status = 'active') AS active_deals,
             (SELECT count(*) FROM engagement_tasks t JOIN emails e ON e.id = t.email_id
                WHERE e.sender_id = s.id AND t.kind = 'open' AND t.status = 'done') AS opens,
             (SELECT count(*) FROM engagement_tasks t JOIN emails e ON e.id = t.email_id
                WHERE e.sender_id = s.id AND t.kind IN ('click','confirm') AND t.status = 'done') AS clicks
           FROM senders s WHERE s.user_id = ? ORDER BY s.last_seen_at DESC""",
        userId,
    ) { SenderStats(it.toSender(), it.int("deal_count"), it.int("active_deals"), it.int("opens"), it.int("clicks")) }

    fun update(id: Long, userId: Long, engagementEnabled: Boolean?, muted: Boolean?) = db.update(
        """UPDATE senders SET engagement_enabled = COALESCE(?, engagement_enabled), muted = COALESCE(?, muted)
           WHERE id = ? AND user_id = ?""",
        engagementEnabled, muted, id, userId,
    )

    fun setAllEngagement(userId: Long, enabled: Boolean) =
        db.update("UPDATE senders SET engagement_enabled = ? WHERE user_id = ?", enabled, userId)
}

/** Maps an email row. [content] is the decrypted body (or empty for metadata-only queries). */
private fun Row.toEmail(content: com.discounteer.security.EmailCipher.Content?) = EmailRecord(
    id = long("id"), userId = long("user_id"), accountId = long("account_id"), senderId = longOrNull("sender_id"),
    messageId = str("message_id"), folder = str("folder"), uid = long("uid"), subject = str("subject"),
    fromAddress = str("from_address"), fromName = str("from_name"), receivedAt = instant("received_at"),
    listId = strOrNull("list_id"), listUnsubscribe = content?.listUnsubscribe, textBody = content?.text,
    htmlBody = content?.html, isPromotional = bool("is_promotional"), isConfirmation = bool("is_confirmation"),
    inSpam = bool("in_spam"), rescuedFromSpam = bool("rescued_from_spam"), llmAt = instantOrNull("llm_at"),
    llmError = strOrNull("llm_error"), isRead = bool("is_read"),
)

/** Every emails column except the (large) content columns. */
private const val EMAIL_META = """e.id, e.user_id, e.account_id, e.sender_id, e.message_id, e.folder, e.uid, e.subject,
    e.from_address, e.from_name, e.received_at, e.list_id, e.is_promotional, e.is_confirmation, e.in_spam,
    e.rescued_from_spam, e.llm_at, e.llm_error, e.is_read"""

data class NewEmail(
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
    val sizeBytes: Int,
    val inSpam: Boolean,
)

data class EmailSummary(
    val email: EmailRecord,
    val senderName: String,
    val dealCount: Int,
    val exclusiveCount: Int,
    val opened: Boolean,
    val clicks: Int,
)

class EmailRepo(private val db: Db, private val cipher: com.discounteer.security.EmailCipher) {
    private val log = org.slf4j.LoggerFactory.getLogger(EmailRepo::class.java)

    /** Decrypts content_enc; falls back to legacy plaintext columns for rows not yet migrated. */
    private fun Row.content(): com.discounteer.security.EmailCipher.Content? {
        val enc = bytes("content_enc")
        if (enc != null) {
            return runCatching { cipher.open(long("user_id"), enc) }.getOrElse {
                log.warn("Can't decrypt content of email {} (was APP_SECRET changed?): {}", long("id"), it.message)
                null
            }
        }
        val legacy = com.discounteer.security.EmailCipher.Content(strOrNull("text_body"), strOrNull("html_body"), strOrNull("list_unsubscribe"))
        return legacy.takeUnless { it.isEmpty }
    }

    private fun Row.full() = toEmail(content())

    /** Inserts a new email; if it already exists (e.g. moved from spam to inbox) updates its location. Returns (id, inserted). */
    fun insertOrRelocate(tx: Tx, e: NewEmail): Pair<Long, Boolean> = tx.one(
        """INSERT INTO emails (user_id, account_id, sender_id, message_id, folder, uid, subject, from_address, from_name,
             received_at, list_id, content_enc, size_bytes, in_spam)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT (account_id, message_id) DO UPDATE SET folder = EXCLUDED.folder, uid = EXCLUDED.uid, in_spam = EXCLUDED.in_spam
           RETURNING id, (xmax = 0) AS inserted""",
        e.userId, e.accountId, e.senderId, e.messageId, e.folder, e.uid, e.subject, e.fromAddress, e.fromName, e.receivedAt,
        e.listId, cipher.seal(e.userId, com.discounteer.security.EmailCipher.Content(e.textBody, e.htmlBody, e.listUnsubscribe)),
        e.sizeBytes, e.inSpam,
    ) { it.long("id") to it.bool("inserted") }!!

    fun exists(accountId: Long, messageId: String): Boolean =
        db.one("SELECT 1 AS x FROM emails WHERE account_id = ? AND message_id = ?", accountId, messageId) { true } ?: false

    fun relocate(accountId: Long, messageId: String, folder: String, uid: Long, inSpam: Boolean) = db.update(
        "UPDATE emails SET folder = ?, uid = ?, in_spam = ? WHERE account_id = ? AND message_id = ?", folder, uid, inSpam, accountId, messageId,
    )

    fun setHeuristicResult(tx: Tx, id: Long, promotional: Boolean, confirmation: Boolean) = tx.update(
        "UPDATE emails SET is_promotional = ?, is_confirmation = ?, heuristic_at = now() WHERE id = ?", promotional, confirmation, id,
    )

    fun byId(id: Long) = db.one("SELECT * FROM emails WHERE id = ?", id) { it.full() }
    fun byIdForUser(id: Long, userId: Long) = db.one("SELECT * FROM emails WHERE id = ? AND user_id = ?", id, userId) { it.full() }

    fun list(userId: Long, q: String?, senderId: Long?, withDealsOnly: Boolean, limit: Int, offset: Int): Pair<List<EmailSummary>, Int> {
        val where = StringBuilder("e.user_id = ?")
        val params = mutableListOf<Any?>(userId)
        if (!q.isNullOrBlank()) { where.append(" AND (e.subject ILIKE ? OR e.from_name ILIKE ? OR e.from_address ILIKE ?)"); repeat(3) { params += "%${q.trim()}%" } }
        if (senderId != null) { where.append(" AND e.sender_id = ?"); params += senderId }
        if (withDealsOnly) where.append(" AND EXISTS (SELECT 1 FROM deals d WHERE d.email_id = e.id)")
        val total = db.one("SELECT count(*) AS n FROM emails e WHERE $where", *params.toTypedArray()) { it.int("n") } ?: 0
        val rows = db.query(
            """SELECT $EMAIL_META, COALESCE(NULLIF(s.display_name, ''), e.from_name, e.from_address) AS sender_name,
                 (SELECT count(*) FROM deals d WHERE d.email_id = e.id) AS deal_count,
                 (SELECT count(*) FROM deals d WHERE d.email_id = e.id AND d.is_exclusive) AS exclusive_count,
                 EXISTS (SELECT 1 FROM engagement_tasks t WHERE t.email_id = e.id AND t.kind = 'open' AND t.status = 'done') AS opened,
                 (SELECT count(*) FROM engagement_tasks t WHERE t.email_id = e.id AND t.kind IN ('click','confirm') AND t.status = 'done') AS clicks
               FROM emails e LEFT JOIN senders s ON s.id = e.sender_id
               WHERE $where ORDER BY e.received_at DESC LIMIT ? OFFSET ?""",
            *(params + limit + offset).toTypedArray(),
        ) { EmailSummary(it.toEmail(null), it.str("sender_name"), it.int("deal_count"), it.int("exclusive_count"), it.bool("opened"), it.int("clicks")) }
        return rows to total
    }

    fun llmPending(backfillDays: Int, limit: Int): List<EmailRecord> = db.query(
        """SELECT * FROM emails WHERE llm_at IS NULL AND llm_attempts < 3
             AND received_at > now() - make_interval(days => ?)
             AND (content_enc IS NOT NULL OR html_body IS NOT NULL OR text_body IS NOT NULL)
           ORDER BY received_at DESC LIMIT ?""",
        backfillDays, limit,
    ) { it.full() }

    fun countLlmPending(backfillDays: Int): Int = db.one(
        """SELECT count(*) AS n FROM emails WHERE llm_at IS NULL AND llm_attempts < 3
             AND received_at > now() - make_interval(days => ?) AND (content_enc IS NOT NULL OR html_body IS NOT NULL OR text_body IS NOT NULL)""",
        backfillDays,
    ) { it.int("n") } ?: 0

    fun markLlmDone(tx: Tx, id: Long, promotional: Boolean, confirmation: Boolean) = tx.update(
        "UPDATE emails SET llm_at = now(), llm_error = NULL, is_promotional = ?, is_confirmation = (is_confirmation OR ?) WHERE id = ?",
        promotional, confirmation, id,
    )

    fun markLlmFailed(id: Long, error: String) =
        db.update("UPDATE emails SET llm_attempts = llm_attempts + 1, llm_error = ? WHERE id = ?", error.take(500), id)

    fun resetLlm(id: Long) = db.update("UPDATE emails SET llm_at = NULL, llm_attempts = 0, llm_error = NULL WHERE id = ?", id)

    fun markRescued(id: Long, inboxFolder: String) = db.update(
        "UPDATE emails SET in_spam = FALSE, rescued_from_spam = TRUE, folder = ?, uid = 0 WHERE id = ?", inboxFolder, id,
    )

    fun requestMarkRead(id: Long) = db.update("UPDATE emails SET mark_read_pending = TRUE WHERE id = ? AND NOT is_read", id)

    data class PendingRead(val id: Long, val folder: String, val uid: Long)

    fun pendingMarkRead(accountId: Long): List<PendingRead> = db.query(
        "SELECT id, folder, uid FROM emails WHERE account_id = ? AND mark_read_pending AND uid > 0 LIMIT 500", accountId,
    ) { PendingRead(it.long("id"), it.str("folder"), it.long("uid")) }

    fun markRead(ids: List<Long>) {
        if (ids.isEmpty()) return
        db.update("UPDATE emails SET is_read = TRUE, mark_read_pending = FALSE WHERE id = ANY(?)", ids.toLongArray())
    }

    fun pruneBodies(): Int = db.update(
        """UPDATE emails e SET content_enc = NULL, html_body = NULL, text_body = NULL, list_unsubscribe = NULL FROM users u
           WHERE e.user_id = u.id AND u.retention_days > 0 AND e.received_at < now() - make_interval(days => u.retention_days)
             AND (e.content_enc IS NOT NULL OR e.html_body IS NOT NULL OR e.text_body IS NOT NULL OR e.list_unsubscribe IS NOT NULL)""",
    )

    /**
     * Encrypts rows stored before encryption at rest existed, then clears their plaintext columns.
     * Returns the number of rows converted. Safe to run on every start.
     */
    fun encryptLegacyContent(batch: Int = 200): Int {
        var total = 0
        while (true) {
            val n = db.tx {
                val rows = query(
                    """SELECT id, user_id, text_body, html_body, list_unsubscribe FROM emails
                       WHERE content_enc IS NULL AND (text_body IS NOT NULL OR html_body IS NOT NULL OR list_unsubscribe IS NOT NULL)
                       ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED""",
                    batch,
                ) { r ->
                    Triple(r.long("id"), r.long("user_id"), com.discounteer.security.EmailCipher.Content(r.strOrNull("text_body"), r.strOrNull("html_body"), r.strOrNull("list_unsubscribe")))
                }
                for ((id, userId, c) in rows) {
                    update(
                        "UPDATE emails SET content_enc = ?, text_body = NULL, html_body = NULL, list_unsubscribe = NULL WHERE id = ?",
                        cipher.seal(userId, c), id,
                    )
                }
                rows.size
            }
            total += n
            if (n < batch) break
        }
        if (total > 0) {
            // Reclaim the dead row versions that still hold the old plaintext.
            runCatching { db.dataSource.connection.use { c -> c.autoCommit = true; c.createStatement().use { it.execute("VACUUM emails") } } }
        }
        return total
    }
}

private fun Row.toDeal(joined: Boolean = false) = Deal(
    id = long("id"), userId = long("user_id"), emailId = long("email_id"), senderId = longOrNull("sender_id"), kind = str("kind"),
    title = str("title"), description = str("description"), code = strOrNull("code"), percentOff = doubleOrNull("percent_off"),
    amountOff = doubleOrNull("amount_off"), currency = strOrNull("currency"), url = strOrNull("url"),
    expiresAt = instantOrNull("expires_at"), isExclusive = bool("is_exclusive"), exclusivityScore = int("exclusivity_score"),
    exclusivityReason = str("exclusivity_reason"), confidence = double("confidence"), source = str("source"), status = str("status"),
    roundupSentAt = instantOrNull("roundup_sent_at"), createdAt = instant("created_at"),
    senderName = if (joined) str("sender_name") else "", senderAddress = if (joined) str("sender_address") else "",
    emailSubject = if (joined) str("email_subject") else "", receivedAt = if (joined) instantOrNull("received_at") else null,
    jevExclusive = doubleOrNull("jev_exclusive"), jevAt = instantOrNull("jev_at"),
)

data class DealFilter(
    val status: String? = "active",
    val exclusive: Boolean? = true,
    val kind: String? = null,
    val senderId: Long? = null,
    val q: String? = null,
    val includeExpired: Boolean = false,
    val emailId: Long? = null,
    val expiringWithinHours: Int? = null,
    val limit: Int = 50,
    val offset: Int = 0,
)

class DealRepo(private val db: Db) {
    private val joinedSelect = """
        SELECT d.*, COALESCE(NULLIF(s.display_name, ''), e.from_name, e.from_address) AS sender_name,
               COALESCE(s.address, e.from_address) AS sender_address, e.subject AS email_subject, e.received_at
        FROM deals d JOIN emails e ON e.id = d.email_id LEFT JOIN senders s ON s.id = d.sender_id
    """.trimIndent()

    fun insert(tx: Tx, userId: Long, emailId: Long, senderId: Long?, c: DealCandidate, source: String): Long = tx.insert(
        """INSERT INTO deals (user_id, email_id, sender_id, kind, title, description, code, percent_off, amount_off, currency, url,
             expires_at, is_exclusive, exclusivity_score, exclusivity_reason, confidence, source)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""",
        userId, emailId, senderId, c.kind.db, c.title.take(200), c.description.take(500), c.code, c.percentOff?.toBigDecimal(),
        c.amountOff?.toBigDecimal(), c.currency, c.url?.take(2000), c.expiresAt, c.isExclusive, c.exclusivityScore,
        c.exclusivityReason.take(300), c.confidence.toFloat(), source,
    )

    fun replaceWith(tx: Tx, dealId: Long, c: DealCandidate, source: String) = tx.update(
        """UPDATE deals SET kind = ?, title = ?, description = ?, code = ?, percent_off = ?, amount_off = ?, currency = ?,
             url = COALESCE(?, url), expires_at = COALESCE(?, expires_at), is_exclusive = ?, exclusivity_score = ?,
             exclusivity_reason = ?, confidence = ?, source = ?, updated_at = now(), jev_at = NULL, jev_attempts = 0
           WHERE id = ?""",
        c.kind.db, c.title.take(200), c.description.take(500), c.code, c.percentOff?.toBigDecimal(), c.amountOff?.toBigDecimal(),
        c.currency, c.url?.take(2000), c.expiresAt, c.isExclusive, c.exclusivityScore, c.exclusivityReason.take(300),
        c.confidence.toFloat(), source, dealId,
    )

    fun forEmail(tx: Tx, emailId: Long): List<Deal> = tx.query("SELECT * FROM deals WHERE email_id = ? ORDER BY id", emailId) { it.toDeal() }
    fun forEmail(emailId: Long): List<Deal> = db.tx { forEmail(this, emailId) }

    fun delete(tx: Tx, ids: List<Long>) {
        if (ids.isNotEmpty()) tx.update("DELETE FROM deals WHERE id = ANY(?)", ids.toLongArray())
    }

    fun list(userId: Long, f: DealFilter): Pair<List<Deal>, Int> {
        val where = StringBuilder("d.user_id = ? AND (s.muted IS NOT TRUE)")
        val params = mutableListOf<Any?>(userId)
        if (f.status != null && f.status != "all") { where.append(" AND d.status = ?"); params += f.status }
        if (f.exclusive != null) { where.append(" AND d.is_exclusive = ?"); params += f.exclusive }
        if (!f.kind.isNullOrBlank()) { where.append(" AND d.kind = ?"); params += f.kind }
        if (f.senderId != null) { where.append(" AND d.sender_id = ?"); params += f.senderId }
        if (f.emailId != null) { where.append(" AND d.email_id = ?"); params += f.emailId }
        if (!f.includeExpired) where.append(" AND (d.expires_at IS NULL OR d.expires_at > now())")
        if (f.expiringWithinHours != null) { where.append(" AND d.expires_at <= now() + make_interval(hours => ?)"); params += f.expiringWithinHours }
        if (!f.q.isNullOrBlank()) {
            where.append(" AND (d.title ILIKE ? OR d.description ILIKE ? OR d.code ILIKE ? OR s.display_name ILIKE ? OR e.subject ILIKE ?)")
            repeat(5) { params += "%${f.q.trim()}%" }
        }
        val total = db.one(
            "SELECT count(*) AS n FROM deals d JOIN emails e ON e.id = d.email_id LEFT JOIN senders s ON s.id = d.sender_id WHERE $where",
            *params.toTypedArray(),
        ) { it.int("n") } ?: 0
        val rows = db.query(
            "$joinedSelect WHERE $where ORDER BY e.received_at DESC, d.id LIMIT ? OFFSET ?",
            *(params + f.limit + f.offset).toTypedArray(),
        ) { it.toDeal(joined = true) }
        return rows to total
    }

    /** Emails that have at least one live deal jev hasn't judged yet, newest first. */
    fun jevPendingEmails(backfillDays: Int, limit: Int): List<Long> = db.query(
        """SELECT email_id FROM deals WHERE jev_at IS NULL AND jev_attempts < 3 AND status = 'active'
             AND created_at > now() - make_interval(days => ?)
           GROUP BY email_id ORDER BY email_id DESC LIMIT ?""",
        backfillDays, limit,
    ) { it.long("email_id") }

    fun countJevPending(backfillDays: Int): Int = db.one(
        """SELECT count(*) AS n FROM deals WHERE jev_at IS NULL AND jev_attempts < 3 AND status = 'active'
             AND created_at > now() - make_interval(days => ?)""",
        backfillDays,
    ) { it.int("n") } ?: 0

    fun applyJev(id: Long, pExclusive: Double, pRedeemable: Double, isExclusive: Boolean, score: Int, reason: String, confidence: Double) = db.update(
        """UPDATE deals SET jev_at = now(), jev_exclusive = ?, jev_redeemable = ?, is_exclusive = ?, exclusivity_score = ?,
             exclusivity_reason = ?, confidence = ?, updated_at = now() WHERE id = ?""",
        pExclusive.toFloat(), pRedeemable.toFloat(), isExclusive, score, reason.take(300), confidence.toFloat(), id,
    )

    /** Counts a failed attempt; after three the deal is left as it is. */
    fun markJevFailed(ids: List<Long>) {
        if (ids.isEmpty()) return
        db.update(
            "UPDATE deals SET jev_attempts = jev_attempts + 1, jev_at = CASE WHEN jev_attempts + 1 >= 3 THEN now() ELSE NULL END WHERE id = ANY(?)",
            ids.toLongArray(),
        )
    }

    fun setStatus(id: Long, userId: Long, status: String) =
        db.update("UPDATE deals SET status = ?, updated_at = now() WHERE id = ? AND user_id = ?", status, id, userId)

    /** New deals for a round-up. */
    fun forRoundup(userId: Long, exclusiveOnly: Boolean, minConfidence: Double, limit: Int = 100): List<Deal> = db.query(
        """$joinedSelect
           WHERE d.user_id = ? AND d.roundup_sent_at IS NULL AND d.status = 'active' AND (s.muted IS NOT TRUE)
             AND (d.expires_at IS NULL OR d.expires_at > now()) AND d.confidence >= ? AND (d.is_exclusive OR NOT ?)
           ORDER BY d.is_exclusive DESC, d.expires_at ASC NULLS LAST, d.confidence DESC LIMIT ?""",
        userId, minConfidence.toFloat(), exclusiveOnly, limit,
    ) { it.toDeal(joined = true) }

    /** Deals already sent that will expire before the next round-up. */
    fun expiringBefore(userId: Long, before: Instant, exclusiveOnly: Boolean, limit: Int = 20): List<Deal> = db.query(
        """$joinedSelect
           WHERE d.user_id = ? AND d.roundup_sent_at IS NOT NULL AND d.status = 'active' AND (s.muted IS NOT TRUE)
             AND d.expires_at > now() AND d.expires_at <= ? AND (d.is_exclusive OR NOT ?)
           ORDER BY d.expires_at ASC LIMIT ?""",
        userId, before, exclusiveOnly, limit,
    ) { it.toDeal(joined = true) }

    fun markRoundupSent(ids: List<Long>) {
        if (ids.isNotEmpty()) db.update("UPDATE deals SET roundup_sent_at = now() WHERE id = ANY(?)", ids.toLongArray())
    }

    data class Stats(val active: Int, val exclusive: Int, val expiringSoon: Int, val used: Int, val codes: Int)

    fun stats(userId: Long): Stats = db.one(
        """SELECT
             count(*) FILTER (WHERE status = 'active' AND (expires_at IS NULL OR expires_at > now())) AS active,
             count(*) FILTER (WHERE status = 'active' AND is_exclusive AND (expires_at IS NULL OR expires_at > now())) AS exclusive,
             count(*) FILTER (WHERE status = 'active' AND expires_at > now() AND expires_at < now() + interval '48 hours') AS expiring,
             count(*) FILTER (WHERE status = 'used') AS used,
             count(*) FILTER (WHERE status = 'active' AND code IS NOT NULL AND (expires_at IS NULL OR expires_at > now())) AS codes
           FROM deals WHERE user_id = ?""",
        userId,
    ) { Stats(it.int("active"), it.int("exclusive"), it.int("expiring"), it.int("used"), it.int("codes")) }!!
}

private fun Row.toTask() = EngagementTask(
    id = long("id"), userId = long("user_id"), emailId = long("email_id"), kind = str("kind"), url = strOrNull("url"),
    scheduledAt = instant("scheduled_at"), status = str("status"), attempts = int("attempts"), httpStatus = intOrNull("http_status"),
    result = strOrNull("result"), completedAt = instantOrNull("completed_at"),
)

class EngagementRepo(private val db: Db) {
    fun schedule(tx: Tx, userId: Long, emailId: Long, kind: String, url: String?, at: Instant) = tx.update(
        "INSERT INTO engagement_tasks (user_id, email_id, kind, url, scheduled_at) VALUES (?, ?, ?, ?, ?)", userId, emailId, kind, url, at,
    )

    /** Atomically claims due tasks (safe if several instances run). */
    fun claimDue(limit: Int): List<EngagementTask> = db.query(
        """UPDATE engagement_tasks SET attempts = attempts + 1, scheduled_at = now() + interval '15 minutes'
           WHERE id IN (SELECT id FROM engagement_tasks WHERE status = 'pending' AND scheduled_at <= now()
                        ORDER BY scheduled_at LIMIT ? FOR UPDATE SKIP LOCKED)
           RETURNING *""",
        limit,
    ) { it.toTask() }

    fun complete(id: Long, status: String, httpStatus: Int?, result: String?) = db.update(
        "UPDATE engagement_tasks SET status = ?, http_status = ?, result = ?, completed_at = now() WHERE id = ?",
        status, httpStatus, result?.take(500), id,
    )

    fun retryAt(id: Long, at: Instant, result: String?) =
        db.update("UPDATE engagement_tasks SET scheduled_at = ?, result = ? WHERE id = ?", at, result?.take(500), id)

    fun forEmail(emailId: Long) = db.query("SELECT * FROM engagement_tasks WHERE email_id = ? ORDER BY scheduled_at", emailId) { it.toTask() }

    fun skipPendingForSender(userId: Long, senderId: Long) = db.update(
        """UPDATE engagement_tasks t SET status = 'skipped', result = 'engagement disabled for sender', completed_at = now()
           FROM emails e WHERE e.id = t.email_id AND t.status = 'pending' AND t.user_id = ? AND e.sender_id = ?""",
        userId, senderId,
    )

    data class Stats(val opens: Int, val clicks: Int, val pending: Int, val rescued: Int)

    fun stats(userId: Long): Stats = db.one(
        """SELECT
             (SELECT count(*) FROM engagement_tasks WHERE user_id = ? AND kind = 'open' AND status = 'done') AS opens,
             (SELECT count(*) FROM engagement_tasks WHERE user_id = ? AND kind IN ('click','confirm') AND status = 'done') AS clicks,
             (SELECT count(*) FROM engagement_tasks WHERE user_id = ? AND status = 'pending') AS pending,
             (SELECT count(*) FROM emails WHERE user_id = ? AND rescued_from_spam) AS rescued""",
        userId, userId, userId, userId,
    ) { Stats(it.int("opens"), it.int("clicks"), it.int("pending"), it.int("rescued")) }!!

    fun pruneOld() = db.update("DELETE FROM engagement_tasks WHERE status <> 'pending' AND completed_at < now() - interval '60 days'")
}

private fun Row.toRoundup() = RoundupSettings(
    userId = long("user_id"), enabled = bool("enabled"), frequency = str("frequency"), intervalHours = int("interval_hours"),
    hourOfDay = int("hour_of_day"), dayOfWeek = int("day_of_week"), dayOfMonth = int("day_of_month"), toAddress = str("to_address"),
    sendAccountId = longOrNull("send_account_id"), exclusiveOnly = bool("exclusive_only"), minConfidence = double("min_confidence"),
    includeExpiring = bool("include_expiring"), sendEmpty = bool("send_empty"), lastSentAt = instantOrNull("last_sent_at"),
    nextRunAt = instantOrNull("next_run_at"),
    customDays = str("custom_days").split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in 1..7 },
    customTimes = str("custom_times").split(',').mapNotNull { runCatching { java.time.LocalTime.parse(it.trim()) }.getOrNull() },
    includeOzbargain = bool("include_ozbargain"),
)

class RoundupRepo(private val db: Db) {
    fun get(userId: Long): RoundupSettings =
        db.one("SELECT * FROM roundup_settings WHERE user_id = ?", userId) { it.toRoundup() } ?: RoundupSettings(userId)

    fun save(s: RoundupSettings) = db.update(
        """INSERT INTO roundup_settings (user_id, enabled, frequency, interval_hours, hour_of_day, day_of_week, day_of_month,
             to_address, send_account_id, exclusive_only, min_confidence, include_expiring, send_empty, next_run_at,
             custom_days, custom_times, include_ozbargain)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT (user_id) DO UPDATE SET enabled = EXCLUDED.enabled, frequency = EXCLUDED.frequency,
             interval_hours = EXCLUDED.interval_hours, hour_of_day = EXCLUDED.hour_of_day, day_of_week = EXCLUDED.day_of_week,
             day_of_month = EXCLUDED.day_of_month, to_address = EXCLUDED.to_address, send_account_id = EXCLUDED.send_account_id,
             exclusive_only = EXCLUDED.exclusive_only, min_confidence = EXCLUDED.min_confidence,
             include_expiring = EXCLUDED.include_expiring, send_empty = EXCLUDED.send_empty, next_run_at = EXCLUDED.next_run_at,
             custom_days = EXCLUDED.custom_days, custom_times = EXCLUDED.custom_times, include_ozbargain = EXCLUDED.include_ozbargain""",
        s.userId, s.enabled, s.frequency, s.intervalHours, s.hourOfDay, s.dayOfWeek, s.dayOfMonth, s.toAddress, s.sendAccountId,
        s.exclusiveOnly, s.minConfidence.toFloat(), s.includeExpiring, s.sendEmpty, s.nextRunAt,
        s.customDays.sorted().joinToString(","), s.customTimes.sorted().joinToString(",") { it.toString() }, s.includeOzbargain,
    )

    fun due(limit: Int): List<RoundupSettings> = db.query(
        "SELECT * FROM roundup_settings WHERE enabled AND next_run_at <= now() ORDER BY next_run_at LIMIT ?", limit,
    ) { it.toRoundup() }

    fun markRun(userId: Long, sent: Boolean, next: Instant?) = db.update(
        "UPDATE roundup_settings SET last_sent_at = CASE WHEN ? THEN now() ELSE last_sent_at END, next_run_at = ? WHERE user_id = ?",
        sent, next, userId,
    )

    fun log(userId: Long, count: Int, status: String, error: String?) = db.update(
        "INSERT INTO roundup_log (user_id, deal_count, status, error) VALUES (?, ?, ?, ?)", userId, count, status, error?.take(500),
    )

    data class LogEntry(val sentAt: Instant, val dealCount: Int, val status: String, val error: String?)

    fun recentLog(userId: Long, limit: Int = 10) = db.query(
        "SELECT * FROM roundup_log WHERE user_id = ? ORDER BY sent_at DESC LIMIT ?", userId, limit,
    ) { LogEntry(it.instant("sent_at"), it.int("deal_count"), it.str("status"), it.strOrNull("error")) }
}
