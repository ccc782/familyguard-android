package com.neubofy.veto.family.net

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.neubofy.veto.family.core.BackoffPolicy
import com.neubofy.veto.family.core.CommandEnvelope
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.core.OutboxItem
import com.neubofy.veto.family.core.OutboxQueue
import com.neubofy.veto.family.core.PeerLiveInfo
import com.neubofy.veto.family.core.PresencePolicy
import com.neubofy.veto.family.crypto.CryptoBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlin.random.Random

class RelayManager private constructor(private val appCtx: Context) {

    companion object {
        private const val DP_OUTBOX_KEY = "relay_outbox_v1"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val NORMAL_READ_TIMEOUT_MS = 15_000
        private const val LONG_POLL_WAIT_SEC = 25
        private const val MAX_PENDING_ACKS = 500
        private const val ACK_BATCH_SIZE = 200
        private const val MAX_PRESENCE_IDS = 50
        private const val PRESENCE_PERSIST_THROTTLE_MS = 30_000L
        private val PIN_HEX_RE = Regex("^[0-9a-f]{64}$")

        @Volatile private var instance: RelayManager? = null

        fun get(ctx: Context): RelayManager =
            instance ?: synchronized(this) {
                instance ?: RelayManager(ctx.applicationContext).also { instance = it }
            }
    }

    private val store: FamilyStore = FamilyStore.get(appCtx)
    private val mainHandler = Handler(Looper.getMainLooper())

    // B2 注入 FamilyEngine.acceptAndDispatchEnvelope；此处不做 claimCmdOnce，避免双重认领
    @Volatile var incomingHandler: ((CommandEnvelope) -> Boolean)? = null

    @Volatile private var running = false
    @Volatile private var scope: CoroutineScope? = null
    @Volatile private var status: String = "中继未启动"
    @Volatile private var unauthorizedPausedForFp: String? = null
    @Volatile private var activePollConn: HttpURLConnection? = null
    @Volatile private var skipPollBackoff = false

    private val sendSignal = Channel<Unit>(Channel.CONFLATED)
    private val pollSignal = Channel<Unit>(Channel.CONFLATED)

    private val outboxLock = Any()
    private var queueLoaded = false
    private var queue = OutboxQueue()

    private val ackLock = Any()
    private val pendingAckIds = LinkedHashSet<String>()
    private val presenceLock = Any()
    private var lastPresencePersistMs = 0L

    @Volatile private var cachedPinFactory: Pair<String, SSLSocketFactory>? = null

    fun statusText(): String = status

    fun start() {
        // start() 显式清除 401 暂停，配置修改后 B2 调用 start/kickPoll 即可恢复
        unauthorizedPausedForFp = null
        synchronized(this) {
            if (!running) {
                running = true
                val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                scope = s
                s.launch { sendLoop() }
                s.launch { pollLoop() }
            }
        }
        status = if (hasBasicConfig(currentCfg())) "中继启动中…" else "中继未配置（缺少 URL 或令牌）"
        sendSignal.trySend(Unit)
        pollSignal.trySend(Unit)
    }

    fun stop() {
        val toCancel: CoroutineScope?
        synchronized(this) {
            running = false
            toCancel = scope
            scope = null
        }
        toCancel?.cancel()
        try { activePollConn?.disconnect() } catch (_: Exception) {}
        activePollConn = null
        status = "中继已停止"
    }

    fun onNetworkAvailable() {
        sendSignal.trySend(Unit)
        pollSignal.trySend(Unit)
        skipPollBackoff = true
        try { activePollConn?.disconnect() } catch (_: Exception) {}
    }

    fun kickPoll() {
        sendSignal.trySend(Unit)
        pollSignal.trySend(Unit)
        skipPollBackoff = true
        try { activePollConn?.disconnect() } catch (_: Exception) {}
    }

    private data class Cfg(val baseUrl: String, val token: String, val pinHex: String, val allowHttp: Boolean) {
        val fingerprint: String get() = "$baseUrl#${token.hashCode()}#$pinHex"
    }

    private fun currentCfg(): Cfg {
        val base = store.getRelayBaseUrl().trim().trimEnd('/')
        val pin = store.relayCertSha256().lowercase().replace(":", "").trim()
        return Cfg(base, store.relayToken(), pin, store.allowInsecureRelayHttp())
    }

    private fun hasBasicConfig(c: Cfg): Boolean =
        c.baseUrl.isNotBlank() && c.token.isNotBlank() && store.isInFamily() &&
            (c.baseUrl.startsWith("https://", ignoreCase = true) ||
                (c.allowHttp && c.baseUrl.startsWith("http://", ignoreCase = true)))

    private fun isRunnable(c: Cfg): Boolean = store.isUserUnlockedNow() && hasBasicConfig(c)

    // ---------------- Outbox 持久化 ----------------

    private fun loadQueueLocked(): OutboxQueue {
        if (queueLoaded) return queue
        val items = ArrayList<OutboxItem>()
        try {
            val raw = store.dpPrefs().getString(DP_OUTBOX_KEY, null)
            if (!raw.isNullOrBlank()) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    items.add(
                        OutboxItem(
                            msgId = o.optString("msgId"),
                            targetId = o.optString("targetId"),
                            packetJson = o.optString("packetJson"),
                            expiresAtMs = o.optLong("expiresAtMs")
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        queue = OutboxQueue(items)
        queueLoaded = true
        return queue
    }

    private fun persistQueueLocked(q: OutboxQueue): Boolean {
        return try {
            val arr = JSONArray()
            for (it in q.all()) {
                arr.put(JSONObject().apply {
                    put("msgId", it.msgId)
                    put("targetId", it.targetId)
                    put("packetJson", it.packetJson)
                    put("expiresAtMs", it.expiresAtMs)
                })
            }
            store.dpPrefs().edit().putString(DP_OUTBOX_KEY, arr.toString()).commit()
        } catch (_: Exception) { false }
    }

    fun enqueueEnvelope(env: CommandEnvelope, targetIds: List<String>): Boolean {
        if (!store.isUserUnlockedNow() || !store.isInFamily()) return false
        val c = currentCfg()
        if (c.baseUrl.isBlank() || c.token.isBlank()) return false
        val now = System.currentTimeMillis()
        val expiresAt = minOf(env.ts + env.ttlSec * 1000L, now + 3_600_000L)
        if (expiresAt <= now) return false
        val plainInner = env.toJson().toString()
        val encText = try {
            RelayCrypto.encryptInner(store.mediaKey(), plainInner)
        } catch (_: Exception) { return false }

        var added = 0
        synchronized(outboxLock) {
            val q = loadQueueLocked()
            for (t in targetIds.distinct()) {
                if (t.isBlank() || t == "*" || !t.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))) continue
                // OutboxQueue 以 msgId 为唯一键：每个 target 分配独立外层 msgId，重试复用持久化后的 msgId 保证幂等
                val outerMsgId = CryptoBox.randomToken(12)
                val packet = RelayPacket(
                    msgId = outerMsgId,
                    familyId = store.familyId(),
                    targetId = t,
                    sentAtMs = now,
                    expiresAtMs = expiresAt,
                    enc = encText
                )
                if (q.enqueue(OutboxItem(outerMsgId, t, packet.toJson().toString(), expiresAt))) added++
            }
            // commit 落盘成功后才唤醒发送循环，进程被杀也不丢；失败时丢弃内存脏改动并重读磁盘
            if (added > 0 && !persistQueueLocked(q)) {
                queueLoaded = false
                return false
            }
        }
        if (added == 0) return false
        sendSignal.trySend(Unit)
        return true
    }

    // ---------------- 发送循环 ----------------

    private suspend fun sendLoop() {
        var failCount = 0
        while (true) {
            ensureActiveLoop()
            val c = currentCfg()
            val fp = c.fingerprint
            if (!isRunnable(c)) {
                status = "中继未运行（未配置、未加入家庭或用户未解锁）"
                withTimeoutOrNull(15_000L) { sendSignal.receive() }
                continue
            }
            if (unauthorizedPausedForFp == fp) {
                status = "中继令牌被拒绝(401)，请检查令牌"
                withTimeoutOrNull(15_000L) { sendSignal.receive() }
                continue
            }

            val now = System.currentTimeMillis()
            val batch: List<OutboxItem>
            synchronized(outboxLock) {
                val q = loadQueueLocked()
                if (q.pruneExpired(now) > 0 && !persistQueueLocked(q)) queueLoaded = false
                batch = q.due(now, 20)
            }
            if (batch.isEmpty()) {
                withTimeoutOrNull(15_000L) { sendSignal.receive() }
                continue
            }

            var fatalPause = false
            var backoffMs = 0L
            for (item in batch) {
                val itemNow = System.currentTimeMillis()
                val remMs = item.expiresAtMs - itemNow
                if (remMs <= 0) {
                    synchronized(outboxLock) {
                        val q = loadQueueLocked()
                        q.remove(listOf(item.msgId))
                        if (!persistQueueLocked(q)) queueLoaded = false
                    }
                    continue
                }
                val ttlSec = ((remMs + 999L) / 1000L).toInt().coerceIn(1, 3600)
                val bodyStr = try {
                    RelayPacket.fromJson(JSONObject(item.packetJson)).sendBody(ttlSec).toString()
                } catch (_: Exception) {
                    synchronized(outboxLock) {
                        val q = loadQueueLocked()
                        q.remove(listOf(item.msgId))
                        if (!persistQueueLocked(q)) queueLoaded = false
                    }
                    continue
                }
                val r = httpJson("POST", c, "/v1/send", bodyStr, NORMAL_READ_TIMEOUT_MS, useToken = true)
                when {
                    r.code == 200 && r.json?.optBoolean("ok") == true -> {
                        synchronized(outboxLock) {
                            val q = loadQueueLocked()
                            q.remove(listOf(item.msgId))
                            if (!persistQueueLocked(q)) queueLoaded = false
                        }
                        failCount = 0
                    }
                    r.code == 400 || r.code == 403 || r.code == 413 -> {
                        synchronized(outboxLock) {
                            val q = loadQueueLocked()
                            q.remove(listOf(item.msgId))
                            if (!persistQueueLocked(q)) queueLoaded = false
                        }
                        store.audit("relay_drop", "中继拒绝指令(HTTP ${r.code})，已从本地发件箱丢弃", item.targetId, store.myMemberId())
                    }
                    r.code == 401 -> {
                        unauthorizedPausedForFp = fp
                        status = "中继令牌被拒绝(401)，请检查令牌"
                        fatalPause = true
                        break
                    }
                    else -> {
                        failCount++
                        backoffMs = BackoffPolicy.nextDelayMs(failCount, 0.8 + Random.nextDouble() * 0.4)
                        break
                    }
                }
            }
            if (backoffMs > 0L) {
                status = "中继发送退避重试中（约 ${backoffMs / 1000}s）"
                withTimeoutOrNull(backoffMs) { sendSignal.receive() }
            } else if (!fatalPause) {
                yield()
            }
        }
    }

    private suspend fun ensureActiveLoop() {
        if (!running) throw CancellationException("RelayManager stopped")
        currentCoroutineContext().ensureActive()
    }

    // ---------------- 长轮询循环 ----------------

    private fun presenceIdsSnapshot(): List<String> {
        val myId = store.myMemberId()
        return store.activeMembers().keys.filter { it != myId }.take(MAX_PRESENCE_IDS)
    }

    private fun ackSnapshot(limit: Int): List<String> =
        synchronized(ackLock) { pendingAckIds.take(limit) }

    private fun removeAcks(ids: List<String>) {
        if (ids.isEmpty()) return
        synchronized(ackLock) { ids.forEach { pendingAckIds.remove(it) } }
    }

    private fun addPendingAck(id: String) {
        if (id.isBlank()) return
        synchronized(ackLock) {
            pendingAckIds.remove(id)
            pendingAckIds.add(id)
            while (pendingAckIds.size > MAX_PENDING_ACKS) {
                val eldest = pendingAckIds.first()
                pendingAckIds.remove(eldest)
            }
        }
    }

    private fun pollBody(c: Cfg, waitSec: Int, ackIds: List<String>): String = JSONObject().apply {
        put("familyId", store.familyId())
        put("memberId", store.myMemberId())
        put("waitSec", waitSec)
        put("ackIds", JSONArray().apply { ackIds.forEach { put(it) } })
        put("presenceMemberIds", JSONArray().apply { presenceIdsSnapshot().forEach { put(it) } })
    }.toString()

    private suspend fun pollLoop() {
        var failCount = 0
        while (true) {
            ensureActiveLoop()
            val c = currentCfg()
            val fp = c.fingerprint
            if (!isRunnable(c)) {
                status = "中继长轮询未运行（未配置、未加入家庭或用户未解锁）"
                withTimeoutOrNull(15_000L) { pollSignal.receive() }
                continue
            }
            if (unauthorizedPausedForFp == fp) {
                status = "中继令牌被拒绝(401)，请检查令牌"
                withTimeoutOrNull(15_000L) { pollSignal.receive() }
                continue
            }

            // 1) 有积压 ACK 时先发 waitSec=0 快速 ACK；收到 200 移除本批 ack
            val fastAcks = ackSnapshot(ACK_BATCH_SIZE)
            if (fastAcks.isNotEmpty()) {
                val r = httpJson("POST", c, "/v1/poll", pollBody(c, 0, fastAcks), (0 + 10) * 1000, useToken = true)
                when {
                    r.code == 200 && r.json?.optBoolean("ok") == true -> {
                        val j = r.json
                        val superseded = j.optBoolean("superseded", false)
                        if (!superseded) removeAcks(fastAcks)
                        handlePollPayload(j)
                        if (superseded) waitInterruptible(2_000L)
                        else continue  // 回到循环顶部继续清剩余 ACK 或进入长轮询
                    }
                    r.code == 401 -> {
                        unauthorizedPausedForFp = fp
                        status = "中继令牌被拒绝(401)，请检查令牌"
                        continue
                    }
                    else -> {
                        failCount++
                        val d = BackoffPolicy.nextDelayMs(failCount, 0.8 + Random.nextDouble() * 0.4)
                        status = "中继 ACK 失败，退避重试中（约 ${d / 1000}s）"
                        waitInterruptible(d)
                        continue
                    }
                }
            }

            // 2) 长轮询 waitSec=25
            val longAcks = ackSnapshot(ACK_BATCH_SIZE)
            val readTimeout = (LONG_POLL_WAIT_SEC + 10) * 1000
            val r = httpJson("POST", c, "/v1/poll", pollBody(c, LONG_POLL_WAIT_SEC, longAcks), readTimeout, useToken = true, trackPoll = true)
            when {
                r.code == 200 && r.json?.optBoolean("ok") == true -> {
                    val j = r.json
                    val superseded = j.optBoolean("superseded", false)
                    if (!superseded) removeAcks(longAcks)
                    val received = handlePollPayload(j)
                    failCount = 0
                    val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                    status = "长轮询在线正常 · 最近同步 $timeStr"
                    if (superseded) {
                        waitInterruptible(2_000L)
                    } else if (received == 0) {
                        // 空轮询立即进入下一轮，若有新指令会通过 pollSignal 唤醒
                    }
                }
                r.code == 401 -> {
                    unauthorizedPausedForFp = fp
                    status = "中继令牌被拒绝(401)，请检查令牌"
                }
                else -> {
                    if (skipPollBackoff) {
                        skipPollBackoff = false
                    } else {
                        failCount++
                        val d = BackoffPolicy.nextDelayMs(failCount, 0.8 + Random.nextDouble() * 0.4)
                        status = "中继连接中断，退避重试中（约 ${d / 1000}s）"
                        waitInterruptible(d)
                    }
                }
            }
        }
    }

    private suspend fun waitInterruptible(ms: Long) {
        withTimeoutOrNull(ms) { pollSignal.receive() }
    }

    /** 处理 messages 与 presence；返回本轮收到的消息条数。每条消息无论成败均加入 pendingAckIds。 */
    private fun handlePollPayload(j: JSONObject): Int {
        val arr = j.optJSONArray("messages")
        var count = 0
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val mo = arr.optJSONObject(i) ?: continue
                val outerId = mo.optString("msgId", "")
                count++
                var shouldAck = true
                try {
                    val expiresAt = mo.optLong("expiresAtMs", 0L)
                    val now = System.currentTimeMillis()
                    if (expiresAt > now) {
                        val encText = mo.optString("enc", "")
                        val innerJson = RelayCrypto.decryptInner(store.mediaKey(), encText)
                        val env = CommandEnvelope.fromJson(JSONObject(innerJson))
                        // 仅粗过滤家庭归属，不 claimCmdOnce；验签/TTL/重放由 B2 acceptAndDispatchEnvelope 原子完成
                        if (env.familyId == store.familyId()) {
                            val handler = incomingHandler
                            if (handler == null) {
                                // handler 尚未注入时不消费不 ACK，保留在服务端队列等 B2 接入后重投
                                shouldAck = false
                            } else {
                                runCatching { handler.invoke(env) }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // 单条解析/解密异常照常 ACK 丢弃，防止毒丸消息永久卡队列
                } finally {
                    if (shouldAck && outerId.isNotBlank()) addPendingAck(outerId)
                }
            }
        }
        mergePresence(j.optJSONObject("presence"))
        return count
    }

    private fun mergePresence(pres: JSONObject?) {
        if (pres == null) return
        val nowLocal = System.currentTimeMillis()
        var merged: PeerLiveInfo? = null
        val members = try { store.activeMembers() } catch (_: Exception) { emptyMap() }
        synchronized(presenceLock) {
            synchronized(store.liveInfo) {
                val keys = pres.keys()
                while (keys.hasNext()) {
                    val mid = keys.next()
                    val po = pres.optJSONObject(mid) ?: continue
                    if (!po.has("lastSeenAgoMs")) continue
                    val ago = po.optLong("lastSeenAgoMs", -1L)
                    if (ago < 0L) continue
                    val seenMs = nowLocal - ago
                    val old = store.liveInfo[mid]
                    if (old != null) {
                        old.lastSeenMs = PresencePolicy.mergeLastSeen(old.lastSeenMs, seenMs)
                        merged = old
                    } else if (members.containsKey(mid)) {
                        val info = PeerLiveInfo(
                            memberId = mid,
                            deviceName = members[mid]?.deviceName ?: "",
                            lastSeenMs = seenMs
                        )
                        store.liveInfo[mid] = info
                        merged = info
                    }
                }
            }
            if (merged != null && nowLocal - lastPresencePersistMs >= PRESENCE_PERSIST_THROTTLE_MS) {
                try {
                    // updateLiveInfo 会将整份 liveInfo 持久化；按 30s 节流调用避免频繁写盘
                    store.updateLiveInfo((merged as PeerLiveInfo).copy())
                    lastPresencePersistMs = nowLocal
                } catch (_: Exception) {}
            }
        }
    }

    // ---------------- HTTP / TLS ----------------

    private class HttpResp(val code: Int, val json: JSONObject?)

    private fun sslFactoryForPin(pinHex: String): SSLSocketFactory? {
        if (!PIN_HEX_RE.matches(pinHex)) return null
        cachedPinFactory?.let { if (it.first == pinHex) return it.second }
        val expectedBytes = pinHex.hexToByteArray()
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates are not trusted")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain == null || chain.isEmpty()) throw CertificateException("Empty server certificate chain")
                val actual = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
                // 仅信任 leaf 证书 SHA-256 pin，常量时间比较防时序侧信道
                if (!MessageDigest.isEqual(expectedBytes, actual)) {
                    throw CertificateException("Server leaf certificate SHA-256 pin mismatch")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), SecureRandom())
        }
        val sf = sslCtx.socketFactory
        cachedPinFactory = pinHex to sf
        return sf
    }

    private fun httpJson(
        method: String,
        c: Cfg,
        path: String,
        body: String?,
        readTimeoutMs: Int,
        useToken: Boolean,
        trackPoll: Boolean = false
    ): HttpResp {
        var conn: HttpURLConnection? = null
        try {
            val u = URL(c.baseUrl + path)
            conn = u.openConnection() as HttpURLConnection
            if (trackPoll) activePollConn = conn
            if (conn is HttpsURLConnection) {
                val sf = sslFactoryForPin(c.pinHex)
                if (sf != null) {
                    conn.sslSocketFactory = sf
                    conn.hostnameVerifier = HostnameVerifier { _, _ -> true }
                }
            }
            conn.requestMethod = method
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = readTimeoutMs
            conn.doInput = true
            if (body != null) conn.doOutput = true
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Connection", "close")
            conn.setRequestProperty("Cache-Control", "no-store")
            if (useToken) conn.setRequestProperty("Authorization", "Bearer ${c.token}")
            if (body != null) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { os -> os.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { readCapped(it, 16384) } ?: ""
            val json = try { JSONObject(text) } catch (_: Exception) { null }
            return HttpResp(code, json)
        } catch (_: Exception) {
            return HttpResp(-1, null)
        } finally {
            if (trackPoll) activePollConn = null
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun readCapped(input: java.io.InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toString("UTF-8")
    }

    private fun String.hexToByteArray(): ByteArray =
        ByteArray(length / 2) { i -> ((Character.digit(this[i * 2], 16) shl 4) + Character.digit(this[i * 2 + 1], 16)).toByte() }

    // ---------------- 连通性测试 ----------------

    fun testConnection(onResult: (String) -> Unit) {
        thread(name = "relay-test-conn") {
            val msg = runConnectionTest()
            // 统一回调主线程，UI 可直接更新控件（无需再自行 runOnUiThread）
            mainHandler.post { onResult(msg) }
        }
    }

    private fun runConnectionTest(): String {
        val c = currentCfg()
        if (c.baseUrl.isBlank()) return "未填写中继 URL"
        if (c.baseUrl.startsWith("http://", ignoreCase = true) && !c.allowHttp) {
            return "中继 URL 为明文 HTTP 且未开启允许 HTTP；公网请使用 https:// 或隧道地址"
        }
        val health = httpJsonRaw("GET", c, "/healthz", null, NORMAL_READ_TIMEOUT_MS, false)
        if (health.errorMsg != null) return health.errorMsg
        if (health.code != 200 || health.json?.optBoolean("ok") != true) {
            return "中继地址不可达或未正确响应 /healthz（HTTP ${health.code}），请检查 URL、端口或 /fg 前缀"
        }
        val fam = store.familyId().ifBlank { "FGTest" }
        val testBody = JSONObject().apply {
            put("familyId", fam)
            put("memberIds", JSONArray())
        }.toString()
        val auth = httpJsonRaw("POST", c, "/v1/presence", testBody, NORMAL_READ_TIMEOUT_MS, true)
        if (auth.errorMsg != null) return auth.errorMsg
        return when {
            auth.code == 200 && auth.json?.optBoolean("ok") == true -> "中继连接成功，TLS/认证正常"
            auth.code == 401 -> "URL 可达但令牌验证失败(401)，请检查中继令牌"
            auth.code == 403 -> "令牌已通过，但家庭 familyId 未被服务端白名单允许(403 family_forbidden)"
            else -> "中继可达，但令牌/家庭校验异常（HTTP ${auth.code}）"
        }
    }

    private class RawResp(val code: Int, val json: JSONObject?, val errorMsg: String?)

    private fun httpJsonRaw(method: String, c: Cfg, path: String, body: String?, readTimeoutMs: Int, useToken: Boolean): RawResp {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(c.baseUrl + path).openConnection() as HttpURLConnection
            if (conn is HttpsURLConnection) {
                val sf = sslFactoryForPin(c.pinHex)
                if (sf != null) {
                    conn.sslSocketFactory = sf
                    conn.hostnameVerifier = HostnameVerifier { _, _ -> true }
                }
            }
            conn.requestMethod = method
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Connection", "close")
            conn.setRequestProperty("Cache-Control", "no-store")
            if (useToken) conn.setRequestProperty("Authorization", "Bearer ${c.token}")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { readCapped(it, 16384) } ?: ""
            val json = try { JSONObject(text) } catch (_: Exception) { null }
            RawResp(code, json, null)
        } catch (e: Exception) {
            var cur: Throwable? = e
            var hasCertErr = false
            var hasSslErr = false
            while (cur != null) {
                if (cur is CertificateException) hasCertErr = true
                if (cur is SSLException) hasSslErr = true
                cur = cur.cause
            }
            val msg = when {
                hasCertErr || e.message.orEmpty().contains("pin mismatch") ->
                    "TLS 证书或 pin 不匹配，请核对证书 SHA-256 指纹（${e.message ?: "证书不受信任"}）"
                hasSslErr || e is SSLException ->
                    "TLS 握手失败，证书可能不受信任或 pin 不匹配（${e.message ?: "SSL 错误"}）"
                e is java.net.UnknownHostException ->
                    "中继域名解析失败（${e.message}），请检查网络与 URL"
                e is java.net.SocketTimeoutException || e is java.net.ConnectException ->
                    "连接中继超时或无法连接（${e.message ?: "网络不可达"}）"
                else ->
                    "中继 URL 不可达：${e.message ?: e.javaClass.simpleName}"
            }
            RawResp(-1, null, msg)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }
}
