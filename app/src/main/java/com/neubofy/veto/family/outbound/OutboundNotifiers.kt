package com.neubofy.veto.family.outbound

import android.content.Context
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.crypto.CryptoBox
import com.neubofy.veto.family.net.PeerClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import javax.activation.DataHandler
import javax.activation.FileDataSource
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart

object OutboundNotifiers {
    private val lastEmailByKey = ConcurrentHashMap<String, Long>()
    private val lastWebhookByKey = ConcurrentHashMap<String, Long>()

    fun emailConfigured(store: FamilyStore): Boolean =
        store.getSetting("smtp_host").isNotBlank() && store.getSetting("smtp_user").isNotBlank() &&
            store.getSetting("smtp_pass").isNotBlank()

    /** Self-to-self email with compact attachments and anti-spam throttling. */
    fun sendEvidenceEmail(
        ctx: Context, store: FamilyStore, subject: String, bodyText: String,
        attachments: List<java.io.File>, throttleKey: String, force: Boolean = false
    ): String {
        if (!emailConfigured(store)) return "email_not_configured"
        val now = System.currentTimeMillis()
        val last = lastEmailByKey[throttleKey] ?: 0L
        if (!force && now - last < 30 * 60_000L) return "email_throttled"
        lastEmailByKey[throttleKey] = now

        return try {
            val host = store.getSetting("smtp_host", "smtp.qq.com")
            val port = store.getSetting("smtp_port", "465").toIntOrNull() ?: 465
            val user = store.getSetting("smtp_user")
            val pass = store.getSetting("smtp_pass")
            val to = store.getSetting("smtp_to").ifBlank { user }

            val props = Properties().apply {
                put("mail.smtp.auth", "true")
                put("mail.smtp.host", host)
                put("mail.smtp.port", port.toString())
                put("mail.smtp.socketFactory.port", port.toString())
                put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory")
                put("mail.smtp.socketFactory.fallback", "false")
                put("mail.smtp.connectiontimeout", "8000")
                put("mail.smtp.timeout", "12000")
            }
            val session = Session.getInstance(props, object : javax.mail.Authenticator() {
                override fun getPasswordAuthentication() = javax.mail.PasswordAuthentication(user, pass)
            })
            val msg = MimeMessage(session)
            msg.setFrom(InternetAddress(user))
            msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to))
            msg.subject = "[家庭防盗告警] $subject"
            val multipart: Multipart = MimeMultipart()
            val textPart = MimeBodyPart()
            textPart.setText(bodyText, "utf-8")
            multipart.addBodyPart(textPart)
            // Cap attachments to 3 files and small size so SMTP sends within seconds
            attachments.take(3).forEach { f ->
                if (f.exists() && f.length() < 3_000_000L) {
                    val bp = MimeBodyPart()
                    bp.dataHandler = DataHandler(FileDataSource(f))
                    bp.fileName = f.name
                    multipart.addBodyPart(bp)
                }
            }
            msg.setContent(multipart)
            msg.sentDate = java.util.Date()
            Transport.send(msg)
            store.audit("email_sent", "已发送邮件告警：$subject", "email", store.deviceName())
            "email_ok"
        } catch (e: Exception) {
            store.audit("email_fail", "邮件发送失败：${e.message}", "email", store.deviceName())
            "email_error:" + (e.message ?: "unknown")
        }
    }

    fun sendWebhook(store: FamilyStore, title: String, text: String, throttleKey: String = "", force: Boolean = true): String {
        val url = store.getSetting("webhook_url")
        if (url.isBlank()) return "webhook_not_configured"
        val now = System.currentTimeMillis()
        val last = lastWebhookByKey[throttleKey] ?: 0L
        if (!force && throttleKey.isNotBlank() && now - last < 120_000L) return "webhook_throttled"
        if (throttleKey.isNotBlank()) lastWebhookByKey[throttleKey] = now

        val payload = if (url.contains("qyapi.weixin.qq.com")) {
            JSONObject().put("msgtype", "text").put("text", JSONObject().put("content", "$title\n$text"))
        } else {
            JSONObject().put("title", title).put("text", text).put("ts", now)
        }
        val code = postFullUrl(url, payload.toString().toByteArray())
        return if (code in 200..299) "webhook_ok" else "webhook_fail:$code"
    }

    private fun postFullUrl(fullUrl: String, body: ByteArray): Int {
        return try {
            val u = java.net.URL(fullUrl)
            val c = u.openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 6000; c.readTimeout = 10000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            c.disconnect()
            code
        } catch (_: Exception) { -1 }
    }

    /** Custom evidence server upload — always AES-GCM encrypted with family mediaKey before leaving device. */
    fun uploadEncryptedBundleToServer(store: FamilyStore, zipBytes: ByteArray, manifestSummary: String): String {
        val serverUrl = store.getSetting("custom_evidence_server")
        if (serverUrl.isBlank()) return "server_not_configured"
        val mKey = store.mediaKey()
        if (mKey.isBlank()) return "no_media_key"
        val packed = CryptoBox.aesEncrypt(mKey, zipBytes) // ivB64:ctB64
        val seed = store.privateSeed()
        val digest = CryptoBox.sha256Hex(packed.toByteArray(Charsets.UTF_8))
        val sig = CryptoBox.signString(seed, "SRVPKG1|" + store.familyId() + "|" + digest)
        val body = JSONObject().apply {
            put("type", "family_evidence_package_v1")
            put("familyId", store.familyId())
            put("senderId", store.myMemberId())
            put("senderDeviceName", store.deviceName())
            put("senderPubB64", store.pubKey())
            put("signature", sig)
            put("sha256Packed", digest)
            put("encrypted", true)
            put("packageIvCipherB64", packed)
            // 外层 summary 固定占位防坐标/SSID 元数据泄露，原摘要 AES-GCM 加密后放入 encryptedSummary
            put("summary", "AES-GCM encrypted family evidence bundle (summary encrypted)")
            put("encryptedSummary", CryptoBox.aesEncrypt(mKey, manifestSummary.toByteArray(Charsets.UTF_8)))
            put("ts", System.currentTimeMillis())
        }
        val r = PeerClient.post(serverUrl, "/upload", body.toString().toByteArray(), connectTimeoutMs = 6000, readTimeoutMs = 25000)
            ?: return "server_unreachable"
        return if (r.code in 200..299) "server_ok" else "server_http_${r.code}"
    }
}
