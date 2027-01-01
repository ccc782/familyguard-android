package com.neubofy.veto.family.net

import com.neubofy.veto.family.crypto.CryptoBox
import org.json.JSONObject
import java.net.URI

data class RelayPacket(
    val v: Int = 1,
    val msgId: String,
    val familyId: String,
    val targetId: String,
    val sentAtMs: Long,
    val expiresAtMs: Long,
    val enc: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("v", v)
        put("msgId", msgId)
        put("familyId", familyId)
        put("targetId", targetId)
        put("sentAtMs", sentAtMs)
        put("expiresAtMs", expiresAtMs)
        put("enc", enc)
    }

    fun sendBody(ttlSec: Int): JSONObject = JSONObject().apply {
        put("familyId", familyId)
        put("targetId", targetId)
        put("msgId", msgId)
        put("ttlSec", ttlSec)
        put("enc", enc)
    }

    companion object {
        fun fromJson(o: JSONObject): RelayPacket = RelayPacket(
            v = o.optInt("v", 1),
            msgId = o.getString("msgId"),
            familyId = o.getString("familyId"),
            targetId = o.getString("targetId"),
            sentAtMs = o.getLong("sentAtMs"),
            expiresAtMs = o.getLong("expiresAtMs"),
            enc = o.getString("enc")
        )
    }
}

object RelayCrypto {
    // 独立派生中继 AES-256 密钥，避免直接复用 mediaKey 于不同上下文
    fun relayKeyB64(mediaKeyB64: String): String =
        CryptoBox.hmacSha256B64(CryptoBox.unb64(mediaKeyB64), "FG_RELAY_AES_V1")

    fun encryptInner(mediaKeyB64: String, plainJson: String): String =
        CryptoBox.aesEncrypt(relayKeyB64(mediaKeyB64), plainJson.toByteArray(Charsets.UTF_8))

    fun decryptInner(mediaKeyB64: String, enc: String): String =
        String(CryptoBox.aesDecrypt(relayKeyB64(mediaKeyB64), enc), Charsets.UTF_8)
}

object RelayUrlRules {
    private val private172Pattern = Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.")

    fun normalize(baseRaw: String, allowInsecureHttp: Boolean): String? {
        val s = baseRaw.trim()
        if (s.isEmpty()) return null
        if (s.contains('@') || s.contains('?') || s.contains('#')) return null
        val uri = try { URI(s) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase() ?: return null
        if (host.isEmpty()) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null

        if (scheme == "http" && !allowInsecureHttp) {
            val localHost = host == "localhost" ||
                host.startsWith("127.") || host.startsWith("10.") ||
                host.startsWith("192.168.") || private172Pattern.containsMatchIn(host)
            if (!localHost) return null
        }

        val cleanPath = (uri.rawPath ?: "").trimEnd('/')
        val authority = host + if (uri.port != -1) ":${uri.port}" else ""
        return "$scheme://$authority$cleanPath"
    }
}
