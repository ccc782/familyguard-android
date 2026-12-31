package com.neubofy.veto.family.crypto

import net.i2p.crypto.eddsa.EdDSAEngine
import net.i2p.crypto.eddsa.EdDSAPrivateKey
import net.i2p.crypto.eddsa.EdDSAPublicKey
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable
import net.i2p.crypto.eddsa.spec.EdDSAPrivateKeySpec
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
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

    fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun unb64(s: String): ByteArray = Base64.getDecoder().decode(s)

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
