package com.discounteer.mail

import com.discounteer.repo.AccountRepo
import com.discounteer.repo.EmailRepo
import com.discounteer.repo.MailAccount
import com.discounteer.repo.UserRepo
import com.discounteer.service.IngestService
import jakarta.mail.FetchProfile
import jakarta.mail.Flags
import jakarta.mail.Folder
import jakarta.mail.Message
import jakarta.mail.Store
import jakarta.mail.UIDFolder
import jakarta.mail.search.ComparisonTerm
import jakarta.mail.search.ReceivedDateTerm
import org.eclipse.angus.mail.imap.IMAPFolder
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.Date

/** Syncs one mailbox: spam folder first (rescuing wanted mail), then the inbox, then pending \Seen flags. */
class ImapPoller(
    private val accounts: AccountRepo,
    private val users: UserRepo,
    private val emails: EmailRepo,
    private val ingest: IngestService,
    private val auth: MailAuth,
) {
    private val log = LoggerFactory.getLogger(ImapPoller::class.java)

    data class Result(val fetched: Int, val newEmails: Int, val newDeals: Int, val rescued: Int, val markedRead: Int)

    companion object {
        const val BATCH = 150
        const val MAX_INITIAL = 400
        const val MAX_MESSAGE_BYTES = 8 * 1024 * 1024
    }

    fun poll(account: MailAccount): Result {
        val user = users.byId(account.userId) ?: return Result(0, 0, 0, 0, 0)
        var store: Store? = null
        return try {
            store = Imap.connect(auth.imap(account))
            val inbox = store.getFolder(account.inboxFolder)
            inbox.open(Folder.READ_WRITE)
            var total = Result(0, 0, 0, 0, 0)

            val spam = Imap.findSpamFolder(store, account.spamFolder)?.takeIf { it.fullName != inbox.fullName }
            if (spam != null) {
                spam.open(Folder.READ_WRITE)
                total += syncFolder(account, user, spam, isSpam = true, inbox = inbox)
            }
            total += syncFolder(account, user, inbox, isSpam = false, inbox = null)
            val marked = applyMarkRead(account, store, inbox)
            total = total.copy(markedRead = marked)

            runCatching { spam?.close(true) }
            runCatching { inbox.close(false) }
            accounts.markPolled(account.id, null)
            total
        } catch (e: Exception) {
            log.warn("Polling account {} ({}) failed: {}", account.id, account.imapHost, e.toString())
            accounts.markPolled(account.id, e.message ?: e::class.simpleName)
            throw e
        } finally {
            runCatching { store?.close() }
        }
    }

    private operator fun Result.plus(o: Result) =
        Result(fetched + o.fetched, newEmails + o.newEmails, newDeals + o.newDeals, rescued + o.rescued, markedRead + o.markedRead)

    private fun syncFolder(account: MailAccount, user: com.discounteer.repo.User, folder: Folder, isSpam: Boolean, inbox: Folder?): Result {
        val uf = folder as UIDFolder
        val uidValidity = uf.uidValidity
        val state = accounts.folderState(account.id, folder.fullName)
        val messages: List<Message> = if (state == null || state.uidValidity != uidValidity) {
            // First sync of this folder (or the server reset UIDs): look back initial_sync_days.
            if (account.initialSyncDays <= 0 || folder.messageCount == 0) {
                val last = if (folder.messageCount == 0) 0L else uf.getUID(folder.getMessage(folder.messageCount))
                accounts.saveFolderState(account.id, folder.fullName, AccountRepo.FolderState(uidValidity, last))
                return Result(0, 0, 0, 0, 0)
            }
            val since = Date.from(Instant.now().minus(Duration.ofDays(account.initialSyncDays.toLong())))
            folder.search(ReceivedDateTerm(ComparisonTerm.GE, since)).toList().takeLast(MAX_INITIAL)
        } else {
            uf.getMessagesByUID(state.lastUid + 1, UIDFolder.MAXUID).filterNotNull()
                // "n:*" returns the highest message even when n is beyond it.
                .filter { uf.getUID(it) > state.lastUid }
        }
        if (messages.isEmpty()) {
            if (state == null || state.uidValidity != uidValidity) accounts.saveFolderState(account.id, folder.fullName, AccountRepo.FolderState(uidValidity, 0))
            return Result(0, 0, 0, 0, 0)
        }

        val batch = messages.sortedBy { uf.getUID(it) }.take(BATCH)
        val fp = FetchProfile().apply {
            add(FetchProfile.Item.ENVELOPE)
            add(FetchProfile.Item.CONTENT_INFO)
            add(FetchProfile.Item.SIZE)
            add(UIDFolder.FetchProfileItem.UID)
            add("List-Unsubscribe"); add("List-Id"); add("Message-ID")
        }
        folder.fetch(batch.toTypedArray(), fp)

        var newEmails = 0
        var newDeals = 0
        var rescued = 0
        var lastUid = state?.takeIf { it.uidValidity == uidValidity }?.lastUid ?: 0L
        val toRescue = ArrayList<Pair<Message, Long>>()
        for (msg in batch) {
            val uid = uf.getUID(msg)
            try {
                val tooBig = runCatching { msg.size }.getOrDefault(0) > MAX_MESSAGE_BYTES
                val parsed = MessageParser.parse(msg, skipBody = tooBig)
                val outcome = ingest.ingest(account, user, parsed, folder.fullName, uid, inSpam = isSpam)
                if (outcome.inserted) {
                    newEmails++
                    newDeals += outcome.extraction?.deals?.size ?: 0
                    if (isSpam && outcome.emailId != null && ingest.shouldRescue(user, outcome)) toRescue += msg to outcome.emailId
                }
            } catch (e: Exception) {
                log.warn("Failed to ingest uid {} in {} for account {}: {}", uid, folder.fullName, account.id, e.toString())
            }
            lastUid = maxOf(lastUid, uid)
        }
        accounts.saveFolderState(account.id, folder.fullName, AccountRepo.FolderState(uidValidity, lastUid))

        if (toRescue.isNotEmpty() && inbox != null) {
            rescued = moveToInbox(folder, inbox, toRescue)
        }
        return Result(batch.size, newEmails, newDeals, rescued, 0)
    }

    private fun moveToInbox(spam: Folder, inbox: Folder, items: List<Pair<Message, Long>>): Int {
        val msgs = items.map { it.first }.toTypedArray()
        return try {
            val imap = spam as? IMAPFolder
            if (imap != null && imap.store.let { (it as org.eclipse.angus.mail.imap.IMAPStore).hasCapability("MOVE") }) {
                imap.moveMessages(msgs, inbox)
            } else {
                spam.copyMessages(msgs, inbox)
                msgs.forEach { it.setFlag(Flags.Flag.DELETED, true) }
                if (imap != null) imap.expunge(msgs) else spam.expunge()
            }
            items.forEach { emails.markRescued(it.second, inbox.fullName) }
            log.info("Rescued {} message(s) from {}", items.size, spam.fullName)
            items.size
        } catch (e: Exception) {
            log.warn("Could not move messages out of spam: {}", e.toString())
            0
        }
    }

    private fun applyMarkRead(account: MailAccount, store: Store, inbox: Folder): Int {
        val pending = emails.pendingMarkRead(account.id)
        if (pending.isEmpty()) return 0
        val done = ArrayList<Long>()
        for ((folderName, items) in pending.groupBy { it.folder }) {
            val folder = if (folderName == inbox.fullName) inbox else store.getFolder(folderName).also {
                if (!it.exists()) return@also
                it.open(Folder.READ_WRITE)
            }
            if (!folder.isOpen) continue
            val uf = folder as UIDFolder
            for (p in items) {
                runCatching {
                    uf.getMessageByUID(p.uid)?.setFlag(Flags.Flag.SEEN, true)
                    done += p.id
                }.onFailure { log.debug("mark read failed for {}: {}", p.id, it.toString()) }
            }
            if (folder !== inbox) runCatching { folder.close(false) }
        }
        emails.markRead(done)
        return done.size
    }
}
