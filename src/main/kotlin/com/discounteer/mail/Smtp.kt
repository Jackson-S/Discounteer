package com.discounteer.mail

import com.discounteer.repo.Security
import jakarta.activation.DataHandler
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import jakarta.mail.util.ByteArrayDataSource
import java.util.Date
import java.util.Properties

data class SmtpSettings(
    val host: String,
    val port: Int,
    val security: Security,
    val username: String?,
    val password: String?,
    val from: String,
    /** When true, [password] is an OAuth access token used with SASL XOAUTH2. */
    val oauth: Boolean = false,
)

data class OutgoingMail(val to: String, val subject: String, val html: String, val text: String)

object Smtp {
    fun session(s: SmtpSettings): Pair<Session, String> {
        val protocol = if (s.security == Security.SSL) "smtps" else "smtp"
        val p = Properties().apply {
            put("mail.transport.protocol", protocol)
            put("mail.$protocol.host", s.host)
            put("mail.$protocol.port", s.port.toString())
            put("mail.$protocol.auth", (!s.username.isNullOrBlank()).toString())
            if (s.oauth) {
                put("mail.$protocol.auth.mechanisms", "XOAUTH2")
                put("mail.$protocol.auth.login.disable", "true")
                put("mail.$protocol.auth.plain.disable", "true")
            }
            put("mail.$protocol.connectiontimeout", "20000")
            put("mail.$protocol.timeout", "60000")
            put("mail.$protocol.writetimeout", "60000")
            if (s.security == Security.SSL) {
                put("mail.smtps.ssl.enable", "true")
                put("mail.smtps.ssl.checkserveridentity", "true")
            }
            if (s.security == Security.STARTTLS) {
                put("mail.smtp.starttls.enable", "true")
                put("mail.smtp.starttls.required", "true")
                put("mail.smtp.ssl.checkserveridentity", "true")
            }
        }
        return Session.getInstance(p) to protocol
    }

    /** Builds a multipart/alternative message. Uses byte data sources so no Activation content handlers are needed. */
    fun build(session: Session, from: String, mail: OutgoingMail): MimeMessage {
        val msg = MimeMessage(session)
        msg.setFrom(InternetAddress(from, "Discounteer", "UTF-8"))
        msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(mail.to))
        msg.setSubject(mail.subject, "UTF-8")
        msg.sentDate = Date()
        msg.setHeader("Auto-Submitted", "auto-generated")
        msg.setHeader("X-Mailer", "Discounteer")
        val alt = MimeMultipart("alternative")
        alt.addBodyPart(MimeBodyPart().apply {
            dataHandler = DataHandler(ByteArrayDataSource(mail.text.toByteArray(Charsets.UTF_8), "text/plain; charset=UTF-8"))
            setHeader("Content-Transfer-Encoding", "quoted-printable")
        })
        alt.addBodyPart(MimeBodyPart().apply {
            dataHandler = DataHandler(ByteArrayDataSource(mail.html.toByteArray(Charsets.UTF_8), "text/html; charset=UTF-8"))
            setHeader("Content-Transfer-Encoding", "quoted-printable")
        })
        msg.setContent(alt)
        msg.saveChanges()
        return msg
    }

    fun send(s: SmtpSettings, mail: OutgoingMail) {
        val (session, protocol) = session(s)
        val msg = build(session, s.from, mail)
        session.getTransport(protocol).use { t ->
            if (s.username.isNullOrBlank()) t.connect() else t.connect(s.host, s.port, s.username, s.password)
            t.sendMessage(msg, msg.allRecipients)
        }
    }

    fun test(s: SmtpSettings) {
        val (session, protocol) = session(s)
        session.getTransport(protocol).use { t ->
            if (s.username.isNullOrBlank()) t.connect() else t.connect(s.host, s.port, s.username, s.password)
        }
    }
}
