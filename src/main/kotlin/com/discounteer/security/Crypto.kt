package com.discounteer.security

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private val random = SecureRandom()

/** AES-256-GCM encryption for mailbox credentials at rest. Output layout: version(1) | iv(12) | ciphertext+tag. */
class SecretBox(secret: String) {
    private val key = SecretKeySpec(sha256("discounteer-secretbox-v1:$secret".toByteArray()), "AES")

    fun encrypt(plain: String): ByteArray {
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return byteArrayOf(1) + iv + ct
    }

    fun decrypt(box: ByteArray): String {
        require(box.size > 13 && box[0] == 1.toByte()) { "Unrecognised secret format" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, box, 1, 12))
        return cipher.doFinal(box, 13, box.size - 13).toString(Charsets.UTF_8)
    }
}

object Passwords {
    private const val ITERATIONS = 210_000
    private const val PREFIX = "pbkdf2-sha256"

    fun hash(password: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val dk = derive(password, salt, ITERATIONS)
        val b64 = Base64.getEncoder().withoutPadding()
        return "$PREFIX$$ITERATIONS$${b64.encodeToString(salt)}$${b64.encodeToString(dk)}"
    }

    fun verify(password: String, stored: String): Boolean {
        val parts = stored.split('$')
        if (parts.size != 4 || parts[0] != PREFIX) return false
        val iterations = parts[1].toIntOrNull() ?: return false
        val dec = Base64.getDecoder()
        val salt = runCatching { dec.decode(parts[2]) }.getOrNull() ?: return false
        val expected = runCatching { dec.decode(parts[3]) }.getOrNull() ?: return false
        return MessageDigest.isEqual(expected, derive(password, salt, iterations))
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}

object Tokens {
    fun newToken(): String {
        val bytes = ByteArray(32).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun hash(token: String): ByteArray = sha256(token.toByteArray(Charsets.UTF_8))
}

fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

/**
 * Encrypts email content at rest (HTML/text bodies and the List-Unsubscribe header, which carries personal
 * tokens). Content is gzip-compressed, then sealed with AES-256-GCM under a key derived from APP_SECRET that
 * is separate from the credentials key. The owning user's id is bound in as associated data, so a row's
 * ciphertext can't be moved to another user's email and still decrypt.
 *
 * Layout: version(1) | iv(12) | ciphertext+tag
 */
class EmailCipher(secret: String) {
    private val key = SecretKeySpec(sha256("discounteer-email-content-v1:$secret".toByteArray()), "AES")

    data class Content(val text: String?, val html: String?, val listUnsubscribe: String?) {
        val isEmpty get() = text == null && html == null && listUnsubscribe == null
    }

    fun seal(userId: Long, c: Content): ByteArray? {
        if (c.isEmpty) return null
        val plain = java.io.ByteArrayOutputStream().also { bos ->
            java.util.zip.GZIPOutputStream(bos).use { gz ->
                val out = java.io.DataOutputStream(gz)
                out.writeByte(1)
                for (field in listOf(c.text, c.html, c.listUnsubscribe)) {
                    if (field == null) out.writeInt(-1) else field.toByteArray(Charsets.UTF_8).let { out.writeInt(it.size); out.write(it) }
                }
                out.flush()
            }
        }.toByteArray()
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad(userId))
        return byteArrayOf(1) + iv + cipher.doFinal(plain)
    }

    fun open(userId: Long, box: ByteArray): Content {
        require(box.size > 13 && box[0] == 1.toByte()) { "Unrecognised email content format" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, box, 1, 12))
        cipher.updateAAD(aad(userId))
        val plain = cipher.doFinal(box, 13, box.size - 13)
        java.io.DataInputStream(java.util.zip.GZIPInputStream(plain.inputStream())).use { inp ->
            require(inp.readUnsignedByte() == 1) { "Unknown email content version" }
            fun field(): String? = inp.readInt().let { n -> if (n < 0) null else ByteArray(n).also(inp::readFully).toString(Charsets.UTF_8) }
            return Content(field(), field(), field())
        }
    }

    private fun aad(userId: Long) = "discounteer-email:$userId".toByteArray()
}
