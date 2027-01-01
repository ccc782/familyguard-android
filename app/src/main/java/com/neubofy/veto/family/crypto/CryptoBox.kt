package com.neubofy.veto.family.crypto

import net.i2p.crypto.eddsa.EdDSAEngine
import net.i2p.crypto.eddsa.EdDSAPrivateKey
import net.i2p.crypto.eddsa.EdDSAPublicKey
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable
import net.i2p.crypto.eddsa.spec.EdDSAPrivateKeySpec
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object CryptoBox {
    private val random = SecureRandom()
    private val params = EdDSANamedCurveTable.ED_25519_CURVE_SPEC

    data class EdKeyPair(val seedB64: String, val pubB64: String)

    // java.util.Base64 为 API 26 新增，minSdk 24 设备会 NoClassDefFoundError，故用纯 Kotlin 标准 Base64 实现
    private val b64Alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()
    private val b64DecodeMap = IntArray(128).apply {
        java.util.Arrays.fill(this, -1)
        b64Alphabet.forEachIndexed { i, c -> this[c.code] = i }
    }

    fun b64(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
            out.append(b64Alphabet[b0 ushr 2])
                .append(b64Alphabet[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            out.append(if (hasB1) b64Alphabet[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
                .append(if (hasB2) b64Alphabet[b2 and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    fun unb64(s: String): ByteArray {
        val clean = StringBuilder(s.length)
        for (ch in s) if (ch > ' ') clean.append(ch)
        var len = clean.length
        if (len == 0) return ByteArray(0)
        var padCount = 0
        while (len > 0 && clean[len - 1] == '=') {
            padCount++
            len--
        }
        require(padCount <= 2 && len % 4 != 1) { "Invalid Base64 length/padding" }
        val rem = len % 4
        val outLen = (len / 4) * 3 + (if (rem == 0) 0 else rem - 1)
        val out = ByteArray(outLen)
        var o = 0
        var i = 0
        fun valAt(idx: Int): Int {
            val c = clean[idx]
            require(c.code in 0 until 128 && b64DecodeMap[c.code] >= 0) { "Invalid Base64 character" }
            return b64DecodeMap[c.code]
        }
        while (i + 4 <= len) {
            val v0 = valAt(i); val v1 = valAt(i + 1); val v2 = valAt(i + 2); val v3 = valAt(i + 3)
            out[o++] = ((v0 shl 2) or (v1 ushr 4)).toByte()
            out[o++] = ((v1 shl 4) or (v2 ushr 2)).toByte()
            out[o++] = ((v2 shl 6) or v3).toByte()
            i += 4
        }
        if (rem == 2) {
            val v0 = valAt(i); val v1 = valAt(i + 1)
            out[o] = ((v0 shl 2) or (v1 ushr 4)).toByte()
        } else if (rem == 3) {
            val v0 = valAt(i); val v1 = valAt(i + 1); val v2 = valAt(i + 2)
            out[o++] = ((v0 shl 2) or (v1 ushr 4)).toByte()
            out[o] = (((v1 shl 4) or (v2 ushr 2)) and 0xFF).toByte()
        }
        return out
    }

    fun generateEd25519(): EdKeyPair {
        val seed = ByteArray(32)
        random.nextBytes(seed)
        val priv = EdDSAPrivateKey(EdDSAPrivateKeySpec(seed, params))
        val pubBytes = priv.getAbyte()
        return EdKeyPair(b64(seed), b64(pubBytes))
    }

    fun pubFromSeedB64(seedB64: String): String {
        val priv = EdDSAPrivateKey(EdDSAPrivateKeySpec(unb64(seedB64), params))
        return b64(priv.getAbyte())
    }

    fun signB64(seedB64: String, message: ByteArray): String {
        val priv = EdDSAPrivateKey(EdDSAPrivateKeySpec(unb64(seedB64), params))
        val engine = EdDSAEngine()
        engine.initSign(priv)
        engine.update(message)
        return b64(engine.sign())
    }

    fun verifyB64(pubB64: String, message: ByteArray, sigB64: String): Boolean {
        return try {
            val pub = EdDSAPublicKey(EdDSAPublicKeySpec(unb64(pubB64), params))
            val engine = EdDSAEngine()
            engine.initVerify(pub)
            engine.update(message)
            engine.verify(unb64(sigB64))
        } catch (_: Exception) {
            false
        }
    }

    fun signString(seedB64: String, message: String): String =
        signB64(seedB64, message.toByteArray(Charsets.UTF_8))

    fun verifyString(pubB64: String, message: String, sigB64: String): Boolean =
        verifyB64(pubB64, message.toByteArray(Charsets.UTF_8), sigB64)

    fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    fun hmacSha256B64(keyBytes: ByteArray, msg: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        return b64(mac.doFinal(msg.toByteArray(Charsets.UTF_8)))
    }

    fun randomToken(bytes: Int = 16): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        return b64(b).replace('+', '-').replace('/', '_').trimEnd('=')
    }

    fun pbkdf2Hash(passcode: String, saltB64: String, iterations: Int = 12_000): String {
        val spec = PBEKeySpec(passcode.toCharArray(), unb64(saltB64), iterations, 256)
        val out = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return b64(out)
    }

    fun newSaltB64(): String {
        val b = ByteArray(16)
        random.nextBytes(b)
        return b64(b)
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** AES-256-GCM: returns ivB64 + ":" + cipherB64. Key must be 32-byte Base64. */
    fun aesEncrypt(keyB64: String, plain: ByteArray): String {
        val key = SecretKeySpec(unb64(keyB64), "AES")
        val iv = ByteArray(12)
        random.nextBytes(iv)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val out = c.doFinal(plain)
        return b64(iv) + ":" + b64(out)
    }

    fun aesDecrypt(keyB64: String, packed: String): ByteArray {
        val parts = packed.split(":")
        require(parts.size == 2) { "bad packed format" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(unb64(keyB64), "AES"), GCMParameterSpec(128, unb64(parts[0])))
        return c.doFinal(unb64(parts[1]))
    }

    fun generateMediaKeyB64(): String {
        val b = ByteArray(32)
        random.nextBytes(b)
        return b64(b)
    }
}
