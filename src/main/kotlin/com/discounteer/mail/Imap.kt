package com.discounteer.mail

import com.discounteer.repo.Security
import jakarta.mail.Folder
import jakarta.mail.Session
import jakarta.mail.Store
import org.eclipse.angus.mail.imap.IMAPFolder
import java.util.Properties

/** [password] is an OAuth access token when [oauth] is true (SASL XOAUTH2). */
data class ImapSettings(val host: String, val port: Int, val security: Security, val username: String, val password: String, val oauth: Boolean = false)

object Imap {
    private val SPAM_NAMES = Regex("(?i)^(\\[gmail]/spam|\\[google mail]/spam|junk|junk e-?mail|junk mail|spam|bulk mail|inbox[./](spam|junk))$")

    fun connect(s: ImapSettings): Store {
        val protocol = if (s.security == Security.SSL) "imaps" else "imap"
        val p = Properties().apply {
            put("mail.store.protocol", protocol)
            put("mail.$protocol.host", s.host)
            put("mail.$protocol.port", s.port.toString())
            put("mail.$protocol.connectiontimeout", "20000")
            put("mail.$protocol.timeout", "60000")
            put("mail.$protocol.writetimeout", "30000")
            put("mail.$protocol.peek", "true") // never set \Seen as a side effect of fetching
            put("mail.$protocol.partialfetch", "false")
            put("mail.$protocol.fetchsize", "65536")
            if (s.oauth) {
                put("mail.$protocol.auth.mechanisms", "XOAUTH2")
                put("mail.$protocol.auth.login.disable", "true")
                put("mail.$protocol.auth.plain.disable", "true")
            }
            if (s.security == Security.SSL) {
                put("mail.imaps.ssl.enable", "true")
                put("mail.imaps.ssl.checkserveridentity", "true")
            }
            if (s.security == Security.STARTTLS) {
                put("mail.imap.starttls.enable", "true")
                put("mail.imap.starttls.required", "true")
                put("mail.imap.ssl.checkserveridentity", "true")
            }
        }
        val store = Session.getInstance(p).getStore(protocol)
        store.connect(s.host, s.port, s.username, s.password)
        return store
    }

    /** Explicit setting wins; otherwise the \Junk special-use attribute, otherwise a well-known name. */
    fun findSpamFolder(store: Store, configured: String?): Folder? {
        if (!configured.isNullOrBlank()) return store.getFolder(configured).takeIf { it.exists() }
        val all = runCatching { store.defaultFolder.list("*").toList() }.getOrDefault(emptyList())
        all.firstOrNull { f -> (f as? IMAPFolder)?.attributes?.any { it.equals("\\Junk", true) || it.equals("\\Spam", true) } == true }?.let { return it }
        return all.firstOrNull { SPAM_NAMES.matches(it.fullName) }
    }

    fun listFolders(store: Store): List<String> =
        runCatching { store.defaultFolder.list("*").filter { (it.type and Folder.HOLDS_MESSAGES) != 0 }.map { it.fullName } }.getOrDefault(emptyList())
}
