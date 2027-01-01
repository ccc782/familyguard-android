package com.neubofy.veto.family.crypto

import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.random.Random

class CryptoBoxBase64Test {
    @Test
    fun b64_matches_java_oracle_for_all_lengths_0_to_200_and_random() {
        for (len in 0..200) {
            val data = ByteArray(len) { ((it * 37 + 11) and 0xFF).toByte() }
            val expected = Base64.getEncoder().encodeToString(data)
            assertEquals("length=$len", expected, CryptoBox.b64(data))
            assertArrayEquals("roundtrip=$len", data, CryptoBox.unb64(expected))
            assertArrayEquals("unb64 own=$len", data, CryptoBox.unb64(CryptoBox.b64(data)))
        }
        val rng = Random(20260101)
        for (iter in 0 until 60) {
            val len = rng.nextInt(0, 1024)
            val data = ByteArray(len) { rng.nextInt(0, 256).toByte() }
            assertEquals(Base64.getEncoder().encodeToString(data), CryptoBox.b64(data))
        }
        // 中文与换行字符串
        val s = "家庭守护:中文与 emoji 😀 跨平台 Base64 对照"
        assertEquals(s, String(CryptoBox.unb64(CryptoBox.b64(s.toByteArray(Charsets.UTF_8))), Charsets.UTF_8))
    }

    @Test
    fun unb64_tolerates_newlines_and_optional_trailing_padding() {
        val raw = "Hello, 家庭守护 Base64!"
        val bytes = raw.toByteArray(Charsets.UTF_8)
        val packed = Base64.getEncoder().encodeToString(bytes)
        val wrapped = packed.chunked(4).joinToString("\r\n")
        assertArrayEquals(bytes, CryptoBox.unb64(wrapped))
        assertArrayEquals(bytes, CryptoBox.unb64(packed.trimEnd('=')))
        assertArrayEquals(bytes, CryptoBox.unb64("  $packed\n"))
        assertArrayEquals(ByteArray(0), CryptoBox.unb64(""))
        assertArrayEquals(ByteArray(0), CryptoBox.unb64("  \n"))
        assertThrows(IllegalArgumentException::class.java) { CryptoBox.unb64("A") }
        assertThrows(IllegalArgumentException::class.java) { CryptoBox.unb64("ab!d") }
    }

    @Test
    fun randomToken_pbkdf2_hmac_aes_still_work_without_java_util_base64() {
        val token = CryptoBox.randomToken(12)
        assertEquals(16, token.length)
        assertTrue(token.matches(Regex("^[A-Za-z0-9_-]+$")))
        // b64 编码 3 字节随机种子应带标准填充，但 token 去掉 = 后仍可由 unb64 还原 12 字节
        val raw12 = CryptoBox.unb64(token + "==")
        assertEquals(12, raw12.size)

        val salt = CryptoBox.newSaltB64()
        val h1 = CryptoBox.pbkdf2Hash("pass12345", salt)
        val h2 = CryptoBox.pbkdf2Hash("pass12345", salt)
        assertEquals(h1, h2)
        assertTrue(CryptoBox.constantTimeEquals(h1, h2))
        assertEquals(16, CryptoBox.unb64(salt).size)

        val keyB64 = CryptoBox.generateMediaKeyB64()
        assertEquals(32, CryptoBox.unb64(keyB64).size)
        val plain = "加密摘要测试中文 payload".toByteArray(StandardCharsets.UTF_8)
        val enc = CryptoBox.aesEncrypt(keyB64, plain)
        assertArrayEquals(plain, CryptoBox.aesDecrypt(keyB64, enc))

        val hmac1 = CryptoBox.hmacSha256B64(CryptoBox.unb64(keyB64), "FG_RELAY_AES_V1")
        val hmac2 = Base64.getEncoder().encodeToString(
            CryptoBox.unb64(CryptoBox.hmacSha256B64(CryptoBox.unb64(keyB64), "FG_RELAY_AES_V1"))
        )
        assertEquals(hmac1, hmac2)
        assertEquals(32, CryptoBox.unb64(hmac1).size)

        val kp = CryptoBox.generateEd25519()
        val sig = CryptoBox.signB64(kp.seedB64, plain)
        assertTrue(CryptoKeyVerify(kp.pubB64, plain, sig))
    }

    private fun CryptoKeyVerify(pub: String, msg: ByteArray, sig: String): Boolean =
        CryptoBox.verifyB64(pub, msg, sig)
}
