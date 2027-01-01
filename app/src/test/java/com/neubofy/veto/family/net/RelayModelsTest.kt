package com.neubofy.veto.family.net

import com.neubofy.veto.family.crypto.CryptoBox
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RelayModelsTest {
    @Test
    fun packet_json_roundtrip_and_send_body() {
        val p = RelayPacket(
            msgId = "msg_12345678",
            familyId = "F_家庭1",
            targetId = "M_target01",
            sentAtMs = 1_700_000_000_123_456L,
            expiresAtMs = 1_700_000_003_723_456L,
            enc = "aXY=:Y3Q="
        )
        val json = p.toJson()
        assertEquals(1, json.getInt("v"))
        assertEquals(p.sentAtMs, json.getLong("sentAtMs"))
        val restored = RelayPacket.fromJson(json)
        assertEquals(p, restored)

        // v 缺省默认 1
        val noV = JSONObject(json.toString()).apply { remove("v") }
        assertEquals(1, RelayPacket.fromJson(noV).v)

        val body = p.sendBody(60)
        assertEquals("F_家庭1", body.getString("familyId"))
        assertEquals("M_target01", body.getString("targetId"))
        assertEquals("msg_12345678", body.getString("msgId"))
        assertEquals(60, body.getInt("ttlSec"))
        assertEquals("aXY=:Y3Q=", body.getString("enc"))
        assertFalse(body.has("sentAtMs"))

        assertThrows(Exception::class.java) {
            RelayPacket.fromJson(JSONObject().put("msgId", "x"))
        }
    }

    @Test
    fun crypto_roundtrip_and_wrong_key_fails() {
        val mediaKey = CryptoBox.generateMediaKeyB64()
        val otherKey = CryptoBox.generateMediaKeyB64()
        val plain = "{\"action\":\"lock\",\"msg\":\"中文加密正文😀\",\"n\":123}"

        val keyB64 = RelayCrypto.relayKeyB64(mediaKey)
        assertEquals(32, CryptoBox.unb64(keyB64).size)
        assertNotEquals(mediaKey, keyB64)

        val enc1 = RelayCrypto.encryptInner(mediaKey, plain)
        val enc2 = RelayCrypto.encryptInner(mediaKey, plain)
        assertNotEquals(enc1, enc2)
        assertTrue(enc1.contains(":"))
        assertEquals(plain, RelayCrypto.decryptInner(mediaKey, enc1))

        assertThrows(Exception::class.java) {
            RelayCrypto.decryptInner(otherKey, enc1)
        }
        assertThrows(Exception::class.java) {
            RelayCrypto.decryptInner(mediaKey, "badformat")
        }
    }

    @Test
    fun url_normalize_rules() {
        assertEquals("https://example.com", RelayUrlRules.normalize(" https://example.com/ ", false))
        assertEquals("https://example.com", RelayUrlRules.normalize("HTTPS://EXAMPLE.COM", false))
        assertEquals("https://example.com:8443/fg", RelayUrlRules.normalize("https://example.com:8443/fg///", false))

        // http 私网与本地允许
        for (u in listOf(
            "http://localhost:18766", "http://127.0.0.1:9000", "http://10.1.2.3",
            "http://192.168.1.50:8080", "http://172.16.0.1", "http://172.31.255.254/fg"
        )) {
            assertNotNull("should allow $u", RelayUrlRules.normalize(u, false))
        }
        assertEquals("http://172.31.255.254/fg", RelayUrlRules.normalize("http://172.31.255.254/fg", false))

        // 公网 http 与 172 边界外拒绝，开启 allowInsecureHttp 后公网 http 放行
        for (u in listOf("http://172.15.255.255", "http://172.32.0.1", "http://8.8.8.8", "http://example.com")) {
            assertNull("should reject $u", RelayUrlRules.normalize(u, false))
            assertNotNull("insecure allowed $u", RelayUrlRules.normalize(u, true))
        }

        // 安全红线：userinfo / query / fragment / 非 http(s) / 空 / 非法端口
        for (bad in listOf(
            "https://user:pass@example.com", "https://user@example.com", "https://example.com?a=1",
            "https://example.com/#frag", "https://example.com#f", "ftp://example.com",
            "ws://example.com", "", "   ", "not-a-url", "https:///path", "https://example.com:99999",
            "https://example.com:0", "https://example.com:abc"
        )) {
            assertNull("should reject $bad", RelayUrlRules.normalize(bad, true))
        }
    }
}
