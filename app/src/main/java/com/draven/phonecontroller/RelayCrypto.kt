package com.draven.phonecontroller

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption for the remote relay. Pure JVM, unit-testable.
 *
 * Everything that crosses the relay (tasks, screen text, status) is gzip + AES-256-GCM sealed with a key
 * derived from the pair code. The relay only sees random topic names and ciphertext. Without the pair
 * code nobody can read a message or forge a command (GCM rejects it).
 */
object RelayCrypto {
    private const val AAD = "swype-relay-v1"
    /** Max characters per relay message; ntfy.sh caps a message at 4096 bytes. */
    const val CHUNK = 3000

    private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** Topic the agent writes commands to and the phone listens on. */
    fun commandTopic(code: String) = "swype-" + hex(sha256("swype-cmd:" + code.trim())).take(32)
    /** Topic the phone writes replies to. */
    fun replyTopic(code: String) = "swype-" + hex(sha256("swype-reply:" + code.trim())).take(32)
    fun hexSha(s: String) = hex(sha256(s))
    private fun key(code: String) = SecretKeySpec(sha256("swype-key:" + code.trim()), "AES")

    fun seal(code: String, plain: String, iv: ByteArray = ByteArray(12).also { SecureRandom().nextBytes(it) }): String {
        val z = ByteArrayOutputStream()
        GZIPOutputStream(z).use { it.write(plain.toByteArray(Charsets.UTF_8)) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(code), GCMParameterSpec(128, iv))
        c.updateAAD(AAD.toByteArray())
        return Base64.getEncoder().encodeToString(iv + c.doFinal(z.toByteArray()))
    }

    /** Returns the plain text, or null if the message is not from someone holding the pair code. */
    fun open(code: String, sealed: String): String? = try {
        val raw = Base64.getDecoder().decode(sealed.trim())
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(code), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        c.updateAAD(AAD.toByteArray())
        val z = c.doFinal(raw.copyOfRange(12, raw.size))
        GZIPInputStream(ByteArrayInputStream(z)).use { String(it.readBytes(), Charsets.UTF_8) }
    } catch (e: Exception) { null }

    /** Splits a sealed message into relay-sized frames: "s1|msgId|i|n|piece". */
    fun frames(msgId: String, sealed: String): List<String> {
        val pieces = sealed.chunked(CHUNK).ifEmpty { listOf("") }
        return pieces.mapIndexed { i, p -> "s1|" + msgId + "|" + i + "|" + pieces.size + "|" + p }
    }
}

/** Puts frames back together. Not thread-safe; one per listener. */
class FrameAssembler(private val maxOpen: Int = 20) {
    private val open = LinkedHashMap<String, Array<String?>>()

    /** Feed one relay message; returns the whole sealed text when its last frame arrives. */
    fun add(frame: String): String? {
        val p = frame.split("|", limit = 5)
        if (p.size != 5 || p[0] != "s1") return null
        val id = p[1]
        val i = p[2].toIntOrNull() ?: return null
        val n = p[3].toIntOrNull() ?: return null
        if (n !in 1..200 || i !in 0 until n) return null
        val parts = open.getOrPut(id) { arrayOfNulls(n) }
        if (parts.size != n) return null
        parts[i] = p[4]
        if (parts.any { it == null }) {
            while (open.size > maxOpen) open.remove(open.keys.first())
            return null
        }
        open.remove(id)
        return parts.joinToString("") { it!! }
    }
}
