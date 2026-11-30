package com.discounteer.mail

import jakarta.mail.Message
import jakarta.mail.Part
import jakarta.mail.internet.ContentType
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMultipart
import jakarta.mail.internet.MimePart
import jakarta.mail.internet.MimePartDataSource
import jakarta.mail.internet.MimeUtility
import java.nio.charset.Charset
import java.security.MessageDigest
import java.time.Instant

data class ParsedMail(
    val messageId: String,
    val fromAddress: String,
    val fromName: String,
    val subject: String,
    val receivedAt: Instant,
    val listId: String?,
    val listUnsubscribe: String?,
    val text: String?,
    val html: String?,
    val sizeBytes: Int,
)

/**
 * Turns a MIME message into text/html bodies without going through Jakarta Activation content handlers
 * (which rely on reflection and are fragile in native images).
 */
object MessageParser {
    const val MAX_HTML = 1_500_000
    const val MAX_TEXT = 500_000
    private const val MAX_DEPTH = 8

    fun parse(msg: Message, skipBody: Boolean = false): ParsedMail {
        val from = msg.from?.firstOrNull() as? InternetAddress
        val fromAddress = from?.address?.lowercase()?.trim() ?: ""
        val fromName = from?.personal?.trim()?.trim('"') ?: ""
        val subject = runCatching { msg.subject }.getOrNull()?.let { decode(it) }?.trim() ?: ""
        val receivedAt = (msg.receivedDate ?: msg.sentDate)?.toInstant() ?: Instant.now()
        val header = { name: String -> runCatching { msg.getHeader(name) }.getOrNull()?.joinToString(", ")?.let { decode(it) }?.trim() }
        val listId = header("List-Id")
        val listUnsub = header("List-Unsubscribe")
        val rawId = header("Message-ID")?.trim()
        val messageId = rawId?.takeIf { it.isNotBlank() } ?: synthesiseId(fromAddress, subject, receivedAt)

        var text: String? = null
        var html: String? = null
        if (!skipBody && msg is MimePart) {
            val bodies = Bodies()
            walk(msg, bodies, 0)
            text = bodies.text?.take(MAX_TEXT)
            html = bodies.html?.take(MAX_HTML)
        }
        return ParsedMail(messageId, fromAddress, fromName, subject, receivedAt, listId, listUnsub, text, html, runCatching { msg.size }.getOrDefault(0).coerceAtLeast(0))
    }

    private class Bodies { var text: String? = null; var html: String? = null }

    private fun walk(part: MimePart, out: Bodies, depth: Int) {
        if (depth > MAX_DEPTH) return
        val ct = runCatching { ContentType(part.contentType ?: "text/plain") }.getOrElse { ContentType("text/plain") }
        val disposition = runCatching { part.disposition }.getOrNull()
        val primary = ct.primaryType.lowercase()
        val sub = ct.subType.lowercase()
        when {
            primary == "multipart" -> {
                val mp = MimeMultipart(MimePartDataSource(part))
                for (i in 0 until mp.count) {
                    val child = mp.getBodyPart(i) as? MimePart ?: continue
                    walk(child, out, depth + 1)
                }
            }
            Part.ATTACHMENT.equals(disposition, ignoreCase = true) -> Unit
            primary == "text" && sub == "html" && out.html == null -> out.html = readText(part, ct)
            primary == "text" && sub == "plain" && out.text == null -> out.text = readText(part, ct)
        }
    }

    private fun readText(part: MimePart, ct: ContentType): String {
        val bytes = part.inputStream.use { it.readNBytes(MAX_HTML * 2) }
        val charsetName = ct.getParameter("charset")?.trim('"', ' ')?.let { MimeUtility.javaCharset(it) } ?: "UTF-8"
        val cs = runCatching { Charset.forName(charsetName) }.getOrDefault(Charsets.UTF_8)
        return String(bytes, cs)
    }

    private fun decode(s: String): String = runCatching { MimeUtility.decodeText(MimeUtility.unfold(s)) }.getOrDefault(s)

    private fun synthesiseId(from: String, subject: String, at: Instant): String {
        val h = MessageDigest.getInstance("SHA-256").digest("$from|$subject|${at.epochSecond}".toByteArray())
        return "<synthetic-" + h.take(12).joinToString("") { "%02x".format(it) } + "@discounteer>"
    }
}
