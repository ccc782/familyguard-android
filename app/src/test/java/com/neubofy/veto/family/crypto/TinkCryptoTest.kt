package com.neubofy.veto.family.crypto

import org.junit.Assert.*
import org.junit.Test

class TinkCryptoTest {

    private val key = CryptoBox.generateMediaKeyB64()

    @Test
    fun derive_key_is_deterministic_and_32_bytes() {
        val a = TinkCrypto.deriveKey(key, "FG_EVIDENCE_TINK_V1")
        val b = TinkCrypto.deriveKey(key, "FG_EVIDENCE_TINK_V1")
        assertEquals(32, a.size)
        assertArrayEquals(a, b)
        // 不同用途标签必须得到不同子密钥（用途隔离，防跨协议重放）
        val other = TinkCrypto.deriveKey(key, "FG_SQLCIPHER_DB_V1")
        assertFalse(a.contentEquals(other))
    }

    @Test
    fun encrypt_decrypt_roundtrip() {
        val plain = "家庭守护证据包 payload 中文".toByteArray(Charsets.UTF_8)
        val packed = TinkCrypto.encrypt(key, plain)
        assertNotNull(packed)
        assertArrayEquals(plain, TinkCrypto.decrypt(key, packed))
    }

    @Test
    fun wrong_key_fails_authentication() {
        val packed = TinkCrypto.encrypt(key, "secret".toByteArray(Charsets.UTF_8))
        val otherKey = CryptoBox.generateMediaKeyB64()
        var failed = false
        try {
            TinkCrypto.decrypt(otherKey, packed)
        } catch (e: Exception) {
            failed = true
        }
        assertTrue("错误密钥必须解密失败", failed)
    }

    @Test
    fun wrong_info_binding_fails() {
        val packed = TinkCrypto.encrypt(key, "payload".toByteArray(Charsets.UTF_8), info = "FG_EVIDENCE_TINK_V1")
        var failed = false
        try {
            TinkCrypto.decrypt(key, packed, info = "FG_OTHER_INFO")
        } catch (e: Exception) {
            failed = true
        }
        assertTrue("用途标签不一致必须解密失败", failed)
    }

    @Test
    fun ciphertext_is_not_plaintext() {
        val plain = "abcdef0123456789".toByteArray(Charsets.UTF_8)
        val packed = TinkCrypto.encrypt(key, plain)
        assertFalse(packed.contains(String(plain, Charsets.UTF_8)))
    }
}
