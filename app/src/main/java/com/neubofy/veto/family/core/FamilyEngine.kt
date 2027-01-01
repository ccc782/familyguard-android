package com.neubofy.veto.family.core

import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import com.neubofy.veto.family.capture.CaptureEngine
import com.neubofy.veto.family.crypto.CryptoBox
import com.neubofy.veto.family.lock.LockController
import com.neubofy.veto.family.lock.SirenService
import com.neubofy.veto.family.net.*
import com.neubofy.veto.family.outbound.OutboundNotifiers
import com.neubofy.veto.family.recovery.RecoveryManager
import com.neubofy.veto.family.triggers.AutoCaller
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class FamilyEngine private constructor(private val appContext: Context) {
    val store = FamilyStore.get(appContext)
    val evidence = EvidenceHub.get(appContext)
    private val enginePrefs = appContext.getSharedPreferences("family_engine_state", Context.MODE_PRIVATE)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var httpServer: FamilyHttpServer? = null
    @Volatile var serverPort: Int = store.port()
        private set
    @Volatile var running: Boolean = false
        private set

    private val urlToMemberCache = ConcurrentHashMap<String, String>()
    private var nsdHelper: com.neubofy.veto.family.net.NsdHelper? = null
    private val lanDiscovery: LanDiscovery by lazy { LanDiscovery(appContext, store, { serverPort }) }
    private val activeInvites = ConcurrentHashMap<String, Long>() // token -> exp
    private val executedRecent = LinkedHashSet<String>()
    private val outboxLock = Any()
    private val heartbeatPersistMs = ConcurrentHashMap<String, Long>()
    private val heartbeatStateTag = ConcurrentHashMap<String, String>()
    private val heartbeatLock = Any()

    init {
        val arrStr = enginePrefs.getString("executed_recent", "[]") ?: "[]"
        try {
            val arr = JSONArray(arrStr)
            for (i in 0 until arr.length()) executedRecent.add(arr.optString(i))
        } catch (_: Exception) {}
        restoreActiveInvites()
        wireDependencies()
    }

    private fun invitesPrefs() = appContext.getSharedPreferences("family_engine_invites", Context.MODE_PRIVATE)

    private fun restoreActiveInvites() {
        val raw = invitesPrefs().getString("active_invites_json", null) ?: return
        try {
            val now = System.currentTimeMillis()
            val o = JSONObject(raw)
            o.keys().forEach { k ->
                val exp = o.optLong(k, 0L)
                if (exp > now) activeInvites[k] = exp
            }
            persistActiveInvites()
        } catch (_: Exception) {}
    }

    private fun persistActiveInvites() {
        val now = System.currentTimeMillis()
        val expired = activeInvites.filterValues { it <= now }.keys
        expired.forEach { activeInvites.remove(it) }
        val o = JSONObject()
        activeInvites.forEach { (k, v) -> o.put(k, v) }
        invitesPrefs().edit().putString("active_invites_json", o.toString()).apply()
    }

    private val relayStartedOnce = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 幂等注入恢复发包与中继收包通道；先注入 incomingHandler 再首次 start，避免 handler 未就绪收消息或高频清 401 暂停。 */
    private fun wireDependencies() {
        runCatching {
            RecoveryManager.get(appContext).transport = RecoveryManager.RecoveryTransport { target, action, params, ttl ->
                runCatching { sendSignedEnvelopeTo(target, action, params, ttl) }.getOrDefault(false)
            }
            val relay = RelayManager.get(appContext)
            relay.incomingHandler = { envIn ->
                runCatching { acceptAndDispatchEnvelope(envIn) == null }.getOrDefault(false)
            }
            if (relayStartedOnce.compareAndSet(false, true)) relay.start()
        }
    }

    @Synchronized
    fun start(): Int {
        try { com.neubofy.veto.family.pair.FaceToFaceManager.ensureStarted(appContext) } catch (_: Exception) {}
        if (store.isUserUnlockedNow()) wireDependencies()
        if (running && httpServer != null) return serverPort
        LockController.applyBaseAntiTamper(appContext)
        LockController.applyLockScreenOwnerInfo(appContext)
        CaptureEngine.registerAudioGuard(appContext)
        var bound = -1
        for (offset in 0 until 12) {
            val tryPort = store.port() + offset
            try {
                val s = FamilyHttpServer(tryPort) { method, uri, query, headers, body ->
                    route(method, uri, query, headers, body)
                }
                val p = s.start()
                httpServer = s
                bound = p
                break
            } catch (_: Exception) {
                try { httpServer?.stop() } catch (_: Exception) {}
                httpServer = null
            }
        }
        if (bound < 0) bound = store.port()
        serverPort = bound
        store.setPort(bound)
        running = true
        try {
            nsdHelper?.stop()
            nsdHelper = com.neubofy.veto.family.net.NsdHelper(appContext, { store.familyId() }, { store.myMemberId() }, { serverPort }).also { it.start() }
        } catch (_: Exception) {}
        try { if (httpServer != null) lanDiscovery.start() } catch (_: Exception) {}
        store.audit("server_start", "本机直连服务已启动，端口 $bound", store.myMemberId(), store.deviceName())
        try { com.neubofy.veto.family.track.StealthTrackManager.onEngineStart(appContext) } catch (_: Exception) {}
        return bound
    }

    @Synchronized
    fun stop() {
        try { lanDiscovery.stop() } catch (_: Exception) {}
        try { nsdHelper?.stop() } catch (_: Exception) {}
        nsdHelper = null
        running = false
        try { httpServer?.stop() } catch (_: Exception) {}
        httpServer = null
    }

    fun restartServer() {
        stop()
        start()
    }

    // ---------------- Network interface discovery ----------------
    fun ownUrls(): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val ifs = java.net.NetworkInterface.getNetworkInterfaces()
            while (ifs.hasMoreElements()) {
                val ni = ifs.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    val h = a.hostAddress ?: continue
                    if (h.contains(":")) continue // IPv4 only for simple URLs
                    if (h.startsWith("127.")) continue
                    out.add("http://$h:$serverPort")
                }
            }
        } catch (_: Exception) {}
        return out.toList()
    }

    fun tailscaleIp(): String? {
        return try {
            val ifs = java.net.NetworkInterface.getNetworkInterfaces()
            while (ifs.hasMoreElements()) {
                val ni = ifs.nextElement()
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val h = addrs.nextElement().hostAddress ?: continue
                    if (!h.contains(":") && h.matches(Regex("^100\\.(6[4-9]|[7-9]\\d|1[01]\\d|12[0-7])\\..*"))) return h
                }
            }
            null
        } catch (_: Exception) { null }
    }

    // ---------------- HTTP routing ----------------
    fun route(method: String, uri: String, query: Map<String, String>, headers: Map<String, String>, body: ByteArray): HttpReply {
        return         when (uri) {
            "/api/v1/ping" -> handlePing()
            "/api/v1/alert" -> handleAlertBroadcast(body)
            "/api/v1/command" -> handleCommandPost(body)
            "/api/v1/task" -> handleTaskQuery(body)
            "/api/v1/media" -> handleMediaGet(query)
            "/api/v1/evidence" -> handleEvidencePush(body)
            "/api/v1/join" -> handleJoin(body)
            "/api/v1/near_pair" -> handleNearPair(body)
            "/api/v1/f2f" -> HttpReply.json(200, String(com.neubofy.veto.family.pair.FaceToFaceManager.handleHttpRequest(appContext, body), Charsets.UTF_8))
            "/api/v1/sync" -> handleSync(body)
            else -> HttpReply.json(404, "{\"error\":\"not_found\"}")
        }
    }

    private fun handlePing(): HttpReply {
        val batt = com.neubofy.veto.utils.Utils.getBatteryLevel(appContext)
        val o = JSONObject().apply {
            put("ok", true)
            put("memberId", store.myMemberId())
            put("deviceName", store.deviceName())
            put("familyId", store.familyId())
            put("port", serverPort)
            put("locked", store.isLocked)
            put("sirenOn", store.isSirenOn)
            put("guard", store.guardActive)
            put("battery", batt)
            put("ts", System.currentTimeMillis())
        }
        return HttpReply.json(200, o.toString())
    }

    private fun verifyEnvelope(env: CommandEnvelope, consumeReplay: Boolean = true): String? {
        val r = EnvelopeVerifier.verify(
            env, store.familyId(), store.myMemberId(), store.activePublicKeys(),
            nowMs = System.currentTimeMillis(), allowSyncRelay = false
        )
        if (r !is EnvelopeVerifier.Result.Ok) return (r as EnvelopeVerifier.Result.Reject).reason
        if (consumeReplay && !store.claimCmdOnce(env.senderId, env.cmdId)) return "replay_persisted"
        return null
    }

    private fun handleAlertBroadcast(body: ByteArray): HttpReply {
        return try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            val env = CommandEnvelope.fromJson(o.optJSONObject("env") ?: o)
            if (env.action != "alert_broadcast") return HttpReply.json(400, "{\"ok\":false}")
            val vr = EnvelopeVerifier.verify(env, store.familyId(), store.myMemberId(), store.activePublicKeys(), allowSyncRelay = true)
            if (vr !is EnvelopeVerifier.Result.Ok || !store.claimCmdOnce(env.senderId, env.cmdId)) return HttpReply.json(403, "{\"ok\":false}")
            val senderName = store.activeMembers()[env.senderId]?.deviceName ?: env.senderId.take(8)
            val title = env.params["title"] ?: "家庭守护通知"
            val text = (env.params["text"] ?: "") + "\n（发送设备：$senderName）"
            store.audit("family_alert", "$title — $text", env.senderId, senderName)
            try {
                val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                nm.createNotificationChannel(android.app.NotificationChannel("family_alerts", "家庭防盗告警", android.app.NotificationManager.IMPORTANCE_HIGH))
                val n = androidx.core.app.NotificationCompat.Builder(appContext, "family_alerts")
                    .setSmallIcon(com.neubofy.veto.R.drawable.ic_notifications).setContentTitle(title).setContentText(text)
                    .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).build()
                nm.notify(env.cmdId.hashCode(), n)
            } catch (_: Exception) {}
            HttpReply.json(200, "{\"ok\":true}")
        } catch (_: Exception) {
            HttpReply.json(400, "{\"ok\":false}")
        }
    }

    private fun handleCommandPost(body: ByteArray): HttpReply {
        return try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            val env = CommandEnvelope.fromJson(o.optJSONObject("env") ?: o)
            val err = acceptAndDispatchEnvelope(env)
            when {
                err == null -> HttpReply.json(200, JSONObject().put("ok", true).put("taskId", env.cmdId).put("queued", true).toString())
                // 重复投递视为成功返回 200，避免发送方误判失败后反复塞入接力队列
                err == "replay_persisted" -> HttpReply.json(200, JSONObject().put("ok", true).put("duplicate", true).toString())
                else -> HttpReply.json(403, "{\"ok\":false,\"error\":${JSONObject.quote(err)}}")
            }
        } catch (e: Exception) {
            HttpReply.json(400, "{\"ok\":false,\"error\":\"bad_json\"}")
        }
    }

    /**
     * 统一签名发包：LAN 直连 -> 公网中继持久队列；两者均未即时进入时，非心跳指令再兜底入 LAN 接力 outbox。
     * 返回 true 仅代表至少进入一个即时通道（LAN 直连 200 或中继入队成功），不代表目标已执行。
     */
    fun sendSignedEnvelopeTo(targetId: String, action: String, params: Map<String, String> = emptyMap(), ttlSec: Long = 120L): Boolean {
        if (targetId.isBlank() || !store.isUserUnlockedNow()) return false
        val effectiveTtl = if (action == "lock" || action == "unlock") minOf(ttlSec, 120L).coerceAtLeast(1L) else ttlSec.coerceAtLeast(1L)
        val env = CommandEnvelope.createSigned(
            store.privateSeed(), store.familyId(), store.myMemberId(), targetId,
            action, params, ttlSec = effectiveTtl
        )
        return dispatchSignedEnvelope(env)
    }

    private fun dispatchSignedEnvelope(env: CommandEnvelope): Boolean {
        val lanOk = runCatching { PeerBroadcaster.sendEnvelopeDirect(store, env) }.getOrDefault(false)
        if (lanOk) return true
        val relayConfigured = store.getRelayBaseUrl().isNotBlank() && store.relayToken().isNotBlank()
        val relayOk = if (relayConfigured) {
            runCatching { RelayManager.get(appContext).enqueueEnvelope(env, listOf(env.targetId)) }.getOrDefault(false)
        } else false
        if (relayOk) return true
        // 心跳绝不塞 LAN outbox，避免离线心跳挤掉锁机/解锁指令；其余指令保留 TTL 内同步接力兜底
        if (env.action != "peer_heartbeat") {
            addToOutbox(env)
            scope.launch { runCatching { runSyncRound(forceUrls = store.urlsForPeer(env.targetId)) } }
        }
        return false
    }

    /**
     * 统一网络接收入口（LAN /api/v1/command 与中继 incomingHandler 共用）。
     * 返回 null 表示已接收并分发/消费（含恢复请求类业务忽略的情况）；非 null 为拒绝原因字符串。
     */
    fun acceptAndDispatchEnvelope(env: CommandEnvelope): String? {
        val nowMs = System.currentTimeMillis()
        val vr = EnvelopeVerifier.verify(
            env, store.familyId(), store.myMemberId(), store.activePublicKeys(),
            nowMs = nowMs, allowSyncRelay = false, checkReplay = false
        )
        if (vr !is EnvelopeVerifier.Result.Ok) return (vr as EnvelopeVerifier.Result.Reject).reason

        // DP commit 持久重放认领只在此处执行一次，且留存至信封过期后额外 5 分钟（支持最长 24h TTL）
        val retainUntil = maxOf(nowMs, env.ts + env.ttlSec * 1000L) + 300_000L
        if (!store.claimCmdOnce(env.senderId, env.cmdId, retainUntil)) return "replay_persisted"
        if (System.currentTimeMillis() > env.ts + env.ttlSec * 1000L) return "expired"

        return when {
            env.action == "peer_heartbeat" -> {
                handlePeerHeartbeat(env)
                null
            }
            env.action in setOf("recovery_unlock_request", "recovery_unlock_approval", "recovery_unlock_reject", "recovery_unlock_cancel") -> {
                // 红线：按 recovery_* 分流后无论业务返回 true/false 均视为已消费，绝不落入 runAction
                runCatching { RecoveryManager.get(appContext).handleRecoveryEnvelope(env) }
                null
            }
            env.action == "unlock" -> {
                if (env.senderId == store.myMemberId()) return "self_network_unlock_forbidden"
                if (store.activeMembers()[env.senderId] == null) return "sender_not_active"
                // 网络来源白名单家人 unlock 走专用解锁通道，不经过本机 runAction 直解分支
                RecoveryManager.get(appContext).onRemoteMemberUnlock(env)
                null
            }
            else -> {
                val senderName = store.activeMembers()[env.senderId]?.deviceName ?: env.senderId.take(10)
                store.audit("cmd_recv", "收到 $senderName 的远程指令：${env.action}", env.senderId, senderName)
                TaskRegistry.register(env.cmdId)
                executeEnvelopeAsync(env)
                null
            }
        }
    }

    private fun parseBoolParam(v: String?): Boolean? = when (v?.trim()?.lowercase()) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }

    private fun handlePeerHeartbeat(env: CommandEnvelope) {
        val nowMs = System.currentTimeMillis()
        synchronized(heartbeatLock) {
            val cur = store.liveInfo[env.senderId] ?: PeerLiveInfo(
                memberId = env.senderId,
                deviceName = store.activeMembers()[env.senderId]?.deviceName ?: env.senderId.take(8)
            )
            cur.lastSeenMs = nowMs
            env.params["battery"]?.toIntOrNull()?.let { cur.battery = it }
            parseBoolParam(env.params["locked"])?.let { cur.locked = it }
            parseBoolParam(env.params["sirenOn"])?.let { cur.sirenOn = it }
            parseBoolParam(env.params["guardActive"])?.let { cur.guardActive = it }
            env.params["lat"]?.toDoubleOrNull()?.let { cur.lat = it }
            env.params["lon"]?.toDoubleOrNull()?.let { cur.lon = it }
            env.params["accuracy"]?.toDoubleOrNull()?.let { cur.accuracy = it }
            cur.offlineAlertSent = false
            val lastPersist = heartbeatPersistMs[env.senderId] ?: 0L
            val stateChangedKey = "${cur.locked}|${cur.sirenOn}|${cur.guardActive}"
            // 内存实时更新每次生效；落盘节流至 15s（locked/siren/guard 状态变化时立即落盘）
            val stateKeyChanged = heartbeatStateTag[env.senderId] != stateChangedKey
            if (stateKeyChanged || nowMs - lastPersist >= 15_000L) {
                heartbeatStateTag[env.senderId] = stateChangedKey
                heartbeatPersistMs[env.senderId] = nowMs
                store.updateLiveInfo(cur)
            } else {
                store.liveInfo[env.senderId] = cur
            }
        }
    }


    private fun handleTaskQuery(body: ByteArray): HttpReply {
        return try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            val env = CommandEnvelope.fromJson(o.optJSONObject("env") ?: o)
            if (env.action != "task_query") return HttpReply.json(400, "{\"error\":\"bad_action\"}")
            val err = verifyEnvelope(env)
            if (err != null) return HttpReply.json(403, "{\"ok\":false,\"error\":${JSONObject.quote(err)}}")
            val taskId = env.params["taskId"] ?: ""
            val st = TaskRegistry.snapshot(taskId)
                ?: return HttpReply.json(200, "{\"ok\":true,\"status\":\"unknown\",\"items\":[],\"media\":[]}")
            val itemsArr = JSONArray()
            st.items.forEach { itemsArr.put(JSONObject().put("type", it.type).put("payload", it.payload).put("ts", it.ts)) }
            val mediaArr = JSONArray()
            st.media.forEach { mediaArr.put(JSONObject().put("mediaId", it.mediaId).put("kind", it.kind).put("token", it.token)) }
            val res = JSONObject().put("ok", true).put("status", st.status).put("items", itemsArr).put("media", mediaArr)
            HttpReply.json(200, res.toString())
        } catch (_: Exception) {
            HttpReply.json(400, "{\"ok\":false,\"error\":\"bad_json\"}")
        }
    }

    private fun handleMediaGet(query: Map<String, String>): HttpReply {
        val taskId = query["task"] ?: return HttpReply.json(400, "{\"error\":\"missing_task\"}")
        val mediaId = query["m"] ?: return HttpReply.json(400, "{\"error\":\"missing_m\"}")
        val token = query["t"] ?: return HttpReply.json(400, "{\"error\":\"missing_t\"}")
        val media = TaskRegistry.findMedia(taskId, mediaId, token) ?: return HttpReply.json(404, "{\"error\":\"not_found\"}")
        val f = File(media.filePath)
        if (!f.exists()) return HttpReply.json(404, "{\"error\":\"file_gone\"}")
        val ct = when (media.kind) {
            "photo" -> "image/jpeg"
            "audio" -> "audio/mp4"
            else -> "application/octet-stream"
        }
        return HttpReply(200, f.readBytes(), ct)
    }

    private fun handleEvidencePush(body: ByteArray): HttpReply {
        if (body.isEmpty() || body.size > 45 * 1024 * 1024) return HttpReply.json(400, "{\"ok\":false}")
        val id = evidence.repo.acceptZipBundle(body, notifyOnLocalDevice = true)
        return if (id != null) HttpReply.json(200, "{\"ok\":true,\"evidenceId\":${JSONObject.quote(id)}}")
        else HttpReply.json(400, "{\"ok\":false,\"error\":\"verify_or_family_mismatch\"}")
    }

    // ---------------- Invite & Join ----------------
    fun issueInvite(): InvitePayload {
        if (!store.isInFamily()) throw IllegalStateException("请先创建家庭")
        val urls = ownUrls() + listOfNotNull(tailscaleIp()?.let { "http://$it:$serverPort" })
        val inv = InvitePayload.create(
            store.familyId(), store.familyName(), store.myMemberId(), store.deviceName(),
            store.pubKey(), store.privateSeed(), urls, ttlMs = 10 * 60_000L
        )
        activeInvites[inv.token] = inv.expMs
        persistActiveInvites()
        return inv
    }

    fun joinFamily(inviteCode: String, manualInviterUrl: String? = null): String {
        val inv = try { InvitePayload.fromCompactCode(inviteCode) } catch (e: Exception) { return "邀请码格式无法解析，请重新扫码或复制完整邀请码" }
        val reason = InvitePayload.verifyReason(inv)
        if (reason != null) return reason
        if (store.isInFamily() && store.familyId() == inv.familyId) return "本机已在这个家庭里"

        val seed = store.privateSeed()
        val pub = store.pubKey()
        val myId = store.myMemberId()
        val proof = CryptoBox.signString(seed, "JOINPROOF|${inv.token}|$myId|$pub")
        val req = JSONObject().apply {
            put("invite", inv.toJson())
            put("joinerPubB64", pub)
            put("joinerMemberId", myId)
            put("joinerDeviceName", store.deviceName())
            put("proofSig", proof)
        }.toString().toByteArray(Charsets.UTF_8)

        val candidates = LinkedHashSet<String>()
        manualInviterUrl?.let { u -> store.normalizeUrl(u)?.let { candidates.add(it) } }
        inv.urls.forEach { u -> store.normalizeUrl(u)?.let { candidates.add(it) } }
        for (base in candidates) {
            val r = PeerClient.post(base, "/api/v1/join", req, connectTimeoutMs = 5000, readTimeoutMs = 15000)
            if (r != null && r.code in 200..299) {
                try {
                    val o = JSONObject(String(r.body, Charsets.UTF_8))
                    if (o.optBoolean("ok")) {
                        val wlObj = o.getJSONObject("whitelist")
                        val arr = if (wlObj.has("m")) wlObj.getJSONArray("m") else JSONArray()
                        val wl = WhitelistOps.fromJsonArray(arr)
                        store.adoptJoinedFamily(
                            o.getString("familyId"), o.getString("familyName"), wl,
                            o.getString("mediaKey"), o.getString("passSalt"), o.getString("passHash")
                        )
                        val respUrls = ArrayList<String>()
                        val ua = o.optJSONArray("urls") ?: JSONArray()
                        for (i in 0 until ua.length()) respUrls.add(ua.optString(i))
                        store.learnPeerUrls(inv.inviterId, respUrls + base)
                        store.addManualUrl(base)
                        store.audit("family_join_net", "成功加入家庭「${o.getString("familyName")}」", inv.familyId, store.deviceName())
                        return "加入成功！已加入家庭「${o.getString("familyName")}」"
                    }
                } catch (e: Exception) {
                    return "加入解析失败：${e.message}"
                }
            }
        }
        return "连不上邀请人手机：请确认两部手机在同一 Wi-Fi（或同一 Tailscale 网络），或填写邀请人 IP 重试。"
    }

    private fun handleJoin(body: ByteArray): HttpReply {
        if (!store.isInFamily()) return HttpReply.json(400, "{\"ok\":false,\"error\":\"not_in_family\"}")
        return try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            val inv = InvitePayload.fromJson(o.getJSONObject("invite"))
            val joinerPub = o.getString("joinerPubB64")
            val joinerId = o.getString("joinerMemberId")
            val joinerName = o.optString("joinerDeviceName", "新成员")
            val proofSig = o.optString("proofSig")
            if (!InvitePayload.verify(inv) || inv.familyId != store.familyId()) {
                return HttpReply.json(403, "{\"ok\":false,\"error\":\"invite_invalid_or_expired\"}")
            }
            // 防自签邀请伪造：必须为本机签发、token 在本机未过期签发记录内；非本机邀请绝不背书签发 MemberRecord
            if (inv.inviterId != store.myMemberId() || inv.inviterPubB64 != store.pubKey() ||
                activeInvites[inv.token] != inv.expMs || System.currentTimeMillis() >= inv.expMs
            ) {
                return HttpReply.json(403, "{\"ok\":false,\"error\":\"invite_not_issued_by_this_device\"}")
            }
            val expectedProof = "JOINPROOF|${inv.token}|$joinerId|$joinerPub"
            if (!CryptoBox.verifyString(joinerPub, expectedProof, proofSig)) {
                return HttpReply.json(403, "{\"ok\":false,\"error\":\"join_proof_invalid\"}")
            }
            // Add inviter pubkey of joiner? Create inviter-endorsed member record signed by US (active member)
            val local = HashMap(store.whitelist())
            val ver = WhitelistOps.nextVersion(local)
            val record = MemberRecord.signedRecord(
                joinerId, joinerName.take(40), joinerPub, ver, false,
                store.myMemberId(), store.privateSeed(), store.pubKey()
            )
            local[joinerId] = record
            saveWhitelistDirect(local)
            // Also learn joiner's URLs later from sync
            store.audit("member_join", "批准新成员「$joinerName」加入家庭", joinerId, store.deviceName())

            val wlWrap = JSONObject().put("m", WhitelistOps.toJsonArray(store.whitelist()))
            val passMeta = store.passMeta()
            val resp = JSONObject().apply {
                put("ok", true)
                put("familyId", store.familyId())
                put("familyName", store.familyName())
                put("whitelist", wlWrap)
                put("mediaKey", store.mediaKey())
                put("passSalt", passMeta.first)
                put("passHash", passMeta.second)
                put("urls", JSONArray(ownUrls() + listOfNotNull(tailscaleIp()?.let { "http://$it:$serverPort" })))
            }
            HttpReply.json(200, resp.toString())
        } catch (e: Exception) {
            HttpReply.json(400, "{\"ok\":false,\"error\":\"bad_request\"}")
        }
    }

    private fun saveWhitelistDirect(wl: Map<String, MemberRecord>) {
        val obj = JSONObject().put("m", WhitelistOps.toJsonArray(wl))
        val f = appContext.getSharedPreferences("family_main_prefs", Context.MODE_PRIVATE)
        f.edit().putString("whitelist_json", obj.toString()).commit()
    }

    // ---------------- Near Pair (LAN one-tap pairing) ----------------
    fun nearbyDevices(): List<NearbyDevice> = lanDiscovery.nearbyDevices()

    private fun handleNearPair(body: ByteArray): HttpReply {
        val o = try { JSONObject(String(body, Charsets.UTF_8)) } catch (_: Exception) {
            return HttpReply.json(400, "{\"ok\":false,\"error\":\"bad_json\"}")
        }
        val joinerId = o.optString("joinerMemberId").trim()
        val joinerPub = o.optString("joinerPubB64").trim()
        val joinerName = o.optString("joinerName", "附近手机").ifBlank { "附近手机" }
        val reqFid = o.optString("familyId", "")
        if (joinerId.isBlank() || joinerPub.isBlank() || joinerId == store.myMemberId()) {
            return HttpReply.json(400, "{\"ok\":false,\"error\":\"bad_member_identity\"}")
        }

        // 双方已在同一家庭时直接返回地址刷新信息，不再重复弹窗配对
        if (store.isInFamily() && reqFid.isNotBlank() && reqFid == store.familyId()) {
            return HttpReply.json(200, JSONObject().apply {
                put("ok", true)
                put("already", true)
                put("familyId", store.familyId())
                put("memberId", store.myMemberId())
                put("inviterMemberId", store.myMemberId())
                put("urls", JSONArray(ownUrls()))
            }.toString())
        }

        val latch = CountDownLatch(1)
        val approved = AtomicBoolean(false)
        val dlgHolder = arrayOfNulls<AlertDialog>(1)
        Handler(Looper.getMainLooper()).post {
            try {
                val dlg = AlertDialog.Builder(appContext, android.R.style.Theme_Material_Light_Dialog_Alert)
                    .setTitle("附近手机请求连接")
                    .setMessage("附近的手机「$joinerName」请求与你建立家庭互助连接。\n是否同意？")
                    .setPositiveButton("同意") { _, _ -> approved.set(true); latch.countDown() }
                    .setNegativeButton("不同意") { _, _ -> approved.set(false); latch.countDown() }
                    .create()
                // applicationContext 弹窗需要悬浮窗类型或 NEW_TASK 意图标记兜底
                try {
                    if (Settings.canDrawOverlays(appContext)) {
                        dlg.window?.setType(
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            else WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
                        )
                    }
                } catch (_: Exception) {}
                dlg.setOnCancelListener { approved.set(false); latch.countDown() }
                dlg.setOnDismissListener { latch.countDown() }
                dlgHolder[0] = dlg
                dlg.show()
            } catch (e: Exception) {
                approved.set(false)
                latch.countDown()
            }
        }

        val finished = try { latch.await(25, TimeUnit.SECONDS) } catch (_: InterruptedException) { false }
        Handler(Looper.getMainLooper()).post {
            try { dlgHolder[0]?.let { if (it.isShowing) it.dismiss() } } catch (_: Exception) {}
        }
        if (!finished) {
            return HttpReply.json(200, JSONObject().put("ok", false).put("error", "等待对方确认超时").toString())
        }
        if (!approved.get()) {
            return HttpReply.json(200, JSONObject().put("ok", false).put("error", "对方不同意连接").toString())
        }

        return try {
            if (!store.isInFamily()) {
                val pm = store.passMeta()
                if (pm.first.isNotBlank() && pm.second.isNotBlank()) {
                    store.createFamilyKeepPasscode("家庭")
                } else {
                    val chars = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
                    val pass = (1..8).map { chars.random() }.joinToString("")
                    store.createFamily("家庭", pass)
                }
            }
            val local = HashMap(store.whitelist())
            val ver = WhitelistOps.nextVersion(local)
            local[joinerId] = MemberRecord.signedRecord(
                joinerId, joinerName.take(40), joinerPub, ver, false,
                store.myMemberId(), store.privateSeed(), store.pubKey()
            )
            saveWhitelistDirect(local)
            store.audit("near_pair", "当面确认批准附近手机「$joinerName」加入家庭", joinerId, store.deviceName())

            val passMeta = store.passMeta()
            val resp = JSONObject().apply {
                put("ok", true)
                put("familyId", store.familyId())
                put("familyName", store.familyName())
                put("whitelist", JSONObject().put("m", WhitelistOps.toJsonArray(store.whitelist())))
                put("mediaKey", store.mediaKey())
                put("passSalt", passMeta.first)
                put("passHash", passMeta.second)
                put("inviterMemberId", store.myMemberId())
                put("memberId", store.myMemberId())
                put("urls", JSONArray(ownUrls() + listOfNotNull(tailscaleIp()?.let { "http://$it:$serverPort" })))
            }
            HttpReply.json(200, resp.toString())
        } catch (e: Exception) {
            HttpReply.json(500, JSONObject().put("ok", false).put("error", e.message ?: "near_pair_failed").toString())
        }
    }

    /** 阻塞式向局域网目标手机发起一键连接，返回可直接 Toast 的中文提示（需在 IO 线程调用）。 */
    fun startNearPair(targetUrl: String): String {
        val base = store.normalizeUrl(targetUrl) ?: return "设备地址无效"
        val reqBody = JSONObject().apply {
            put("familyId", store.familyId())
            put("joinerName", store.deviceName())
            put("joinerMemberId", store.myMemberId())
            put("joinerPubB64", store.pubKey())
            put("reqId", CryptoBox.randomToken(12))
        }.toString().toByteArray(Charsets.UTF_8)

        val r = try {
            PeerClient.post(base, "/api/v1/near_pair", reqBody, connectTimeoutMs = 4000, readTimeoutMs = 30000)
        } catch (_: Exception) { null } ?: return "连不上这台手机，请确认你们在同一 Wi-Fi"

        val o = try { JSONObject(String(r.body, Charsets.UTF_8)) } catch (_: Exception) { null }
        if (r.code !in 200..299 || o == null || !o.optBoolean("ok")) {
            val err = o?.optString("error")?.takeIf { it.isNotBlank() } ?: "响应异常(${r.code})"
            return "对方未同意或连接失败：$err"
        }

        val respUrls = ArrayList<String>()
        val ua = o.optJSONArray("urls") ?: JSONArray()
        for (i in 0 until ua.length()) ua.optString(i).takeIf { it.isNotBlank() }?.let { respUrls.add(it) }
        var peerMid = o.optString("memberId").ifBlank { o.optString("inviterMemberId") }

        if (o.optBoolean("already")) {
            if (peerMid.isBlank()) peerMid = discoverPeerMemberId(base) ?: ""
            if (peerMid.isNotBlank()) store.learnPeerUrls(peerMid, respUrls + base)
            store.addManualUrl(base)
            return "已在同一家庭，已刷新直连通道！"
        }

        return try {
            val wlObj = o.getJSONObject("whitelist")
            val arr = if (wlObj.has("m")) wlObj.getJSONArray("m") else JSONArray()
            val wl = WhitelistOps.fromJsonArray(arr)
            store.adoptJoinedFamily(
                o.getString("familyId"), o.getString("familyName"), wl,
                o.getString("mediaKey"), o.getString("passSalt"), o.getString("passHash")
            )
            if (peerMid.isBlank()) peerMid = discoverPeerMemberId(base) ?: ""
            if (peerMid.isNotBlank()) store.learnPeerUrls(peerMid, respUrls + base)
            store.addManualUrl(base)
            store.audit("near_pair_ok", "一键互连加入家庭「${o.getString("familyName")}」", peerMid.ifBlank { "peer" }, store.deviceName())
            "连接成功！已加入家庭「${o.getString("familyName")}」"
        } catch (e: Exception) {
            "连接解析失败：${e.message ?: "unknown"}"
        }
    }

    // ---------------- Sync & Evidence mutual backup & Outbox relay ----------------
    private fun readOutbox(): MutableMap<String, MutableMap<String, CommandEnvelope>> {
        val s = enginePrefs.getString("outbox_json", "{}") ?: "{}"
        val out = HashMap<String, MutableMap<String, CommandEnvelope>>()
        try {
            val o = JSONObject(s)
            o.keys().forEach { target ->
                val arr = o.optJSONArray(target) ?: JSONArray()
                val m = LinkedHashMap<String, CommandEnvelope>()
                for (i in 0 until arr.length()) {
                    try {
                        val e = CommandEnvelope.fromJson(arr.getJSONObject(i))
                        if (System.currentTimeMillis() <= e.ts + e.ttlSec * 1000L) m[e.cmdId] = e
                    } catch (_: Exception) {}
                }
                if (m.isNotEmpty()) out[target] = m
            }
        } catch (_: Exception) {}
        return out.toMutableMap()
    }

    private fun writeOutbox(map: Map<String, MutableMap<String, CommandEnvelope>>) {
        val o = JSONObject()
        map.forEach { (t, m) ->
            val arr = JSONArray()
            m.values.forEach { arr.put(it.toJson()) }
            if (arr.length() > 0) o.put(t, arr)
        }
        enginePrefs.edit().putString("outbox_json", o.toString()).apply()
    }

    private fun pruneOutboxByExecuted(ids: Collection<String>) {
        synchronized(outboxLock) {
            val map = readOutbox()
            map.values.forEach { m -> ids.forEach { id -> m.remove(id) } }
            writeOutbox(map)
        }
    }

    private fun addToOutbox(env: CommandEnvelope) {
        synchronized(outboxLock) {
            val map = readOutbox()
            val m = map.getOrPut(env.targetId) { LinkedHashMap() }
            m[env.cmdId] = env
            while (m.size > 30) m.remove(m.keys.first())
            writeOutbox(map)
        }
    }

    fun markCommandExecutedLocally(cmdId: String) {
        synchronized(this) {
            executedRecent.add(cmdId)
            while (executedRecent.size > 400) executedRecent.remove(executedRecent.first())
            enginePrefs.edit().putString("executed_recent", JSONArray(executedRecent.toList()).toString()).apply()
        }
        pruneOutboxByExecuted(listOf(cmdId))
    }

    fun sendCommand(targetId: String, action: String, params: Map<String, String> = emptyMap(), ttlSec: Long = 3600L): Pair<Boolean, String> {
        val effectiveTtl = if (action == "lock" || action == "unlock") minOf(ttlSec, 120L).coerceAtLeast(1L) else ttlSec.coerceAtLeast(1L)
        val env = CommandEnvelope.createSigned(
            store.privateSeed(), store.familyId(), store.myMemberId(), targetId,
            action, params, ttlSec = effectiveTtl
        )
        if (targetId == store.myMemberId() || targetId == "self") {
            // 本机直调绝不解锁（解锁只走家人远程签名或恢复密码家人审批）
            if (action == "unlock") return Pair(false, env.cmdId)
            TaskRegistry.register(env.cmdId)
            executeEnvelopeAsync(env)
            return Pair(true, env.cmdId)
        }
        val ok = dispatchSignedEnvelope(env)
        return Pair(ok, env.cmdId)
    }

    /** Remote helper: poll task result from peer until done or timeout. */
    suspend fun queryRemoteTask(peerUrl: String, taskId: String, timeoutMs: Long = 35_000L): JSONObject {
        val start = System.currentTimeMillis()
        var lastJson = JSONObject()
        while (System.currentTimeMillis() - start < timeoutMs) {
            val q = CommandEnvelope.createSigned(
                store.privateSeed(), store.familyId(), store.myMemberId(), urlToMemberCache[peerUrl] ?: "*",
                "task_query", mapOf("taskId" to taskId), ttlSec = 60L
            )
            // task_query envelope verification requires targetId == receiver's memberId; discover via ping if unknown
            val targetMid = urlToMemberCache[peerUrl] ?: discoverPeerMemberId(peerUrl) ?: ""
            val finalQ = if (targetMid.isNotBlank() && q.targetId != targetMid) q.copy(
                targetId = targetMid, signature = CryptoBox.signString(
                    store.privateSeed(),
                    q.copy(targetId = targetMid, signature = "").canonical()
                )
            ) else q
            val r = PeerClient.post(peerUrl, "/api/v1/task", JSONObject().put("env", finalQ.toJson()).toString().toByteArray(), connectTimeoutMs = 3000, readTimeoutMs = 10000)
            if (r != null && r.code in 200..299) {
                val o = JSONObject(String(r.body, Charsets.UTF_8))
                lastJson = o
                if (o.optString("status") in listOf("ok", "error", "done")) return o
            }
            delay(1500L)
        }
        return lastJson
    }

    private fun discoverPeerMemberId(url: String): String? {
        urlToMemberCache[url]?.let { return it }
        val r = PeerClient.get(url, "/api/v1/ping", connectTimeoutMs = 2500, readTimeoutMs = 4000) ?: return null
        if (r.code !in 200..299) return null
        return try {
            val o = JSONObject(String(r.body, Charsets.UTF_8))
            val mid = o.optString("memberId")
            if (mid.isNotBlank()) { urlToMemberCache[url] = mid; mid } else null
        } catch (_: Exception) { null }
    }

    private fun handleSync(body: ByteArray): HttpReply {
        return try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            val env = CommandEnvelope.fromJson(o.optJSONObject("env") ?: o)
            if (env.action != "sync") return HttpReply.json(400, "{\"error\":\"bad_action\"}")
            val err = verifyEnvelope(env)
            if (err != null) return HttpReply.json(403, "{\"ok\":false,\"error\":${JSONObject.quote(err)}}")
            urlToMemberCache["peer_${env.senderId}"] = env.senderId
            val d = JSONObject(env.params["data"] ?: "{}")
            processVerifiedSyncData(env.senderId, d)

            val respData = buildSyncData(peerKnownEvidenceIds = jsonArrayToStringSet(d.optJSONArray("evIds")), forPeerId = env.senderId)
            val respEnv = CommandEnvelope.createSigned(
                store.privateSeed(), store.familyId(), store.myMemberId(), env.senderId,
                "sync_resp", mapOf("data" to respData.toString()), ttlSec = 300L
            )
            HttpReply.json(200, JSONObject().put("ok", true).put("env", respEnv.toJson()).toString())
        } catch (e: Exception) {
            HttpReply.json(400, "{\"ok\":false,\"error\":\"sync_failed\"}")
        }
    }

    private fun jsonArrayToStringSet(arr: JSONArray?): Set<String> {
        val s = HashSet<String>()
        if (arr != null) for (i in 0 until arr.length()) s.add(arr.optString(i))
        return s
    }

    private fun buildSyncData(peerKnownEvidenceIds: Set<String> = emptySet(), forPeerId: String? = null): JSONObject {
        val lastFix = LocationAndRadio.lastKnownFix(appContext)
        val locObj = if (lastFix != null) JSONObject().put("lat", lastFix.lat).put("lon", lastFix.lon).put("accuracy", lastFix.accuracy).put("timeMs", lastFix.timeMs) else JSONObject()
        val radio = LocationAndRadio.collectRadioWifiJson(appContext)
        val outboxMap = readOutbox()
        val directForPeer = JSONObject()
        // directEnvs 只携带请求方自己的定向信封，避免 params 明文泄露给其他成员
        if (!forPeerId.isNullOrBlank()) {
            outboxMap[forPeerId]?.values?.forEach { env ->
                if (env.targetId == forPeerId) directForPeer.put(forPeerId, (directForPeer.optJSONArray(forPeerId) ?: JSONArray()).put(env.toJson()))
            }
        }

        val allIds = evidence.repo.listManifests(150).map { it.evidenceId }.filter { !peerKnownEvidenceIds.contains(it) }
        val pushArr = JSONArray()
        var bytesBudget = 3_500_000 // max ~3.5MB raw bundles per sync response to stay responsive
        for (id in allIds) {
            if (pushArr.length() >= 3 || bytesBudget <= 0) break
            val z = evidence.repo.getZipBundle(id) ?: continue
            if (z.size > bytesBudget || z.size > 2_000_000) continue
            bytesBudget -= z.size
            pushArr.put(JSONObject().put("id", id).put("b64", CryptoBox.b64(z)))
        }

        val outboxJsonObj = JSONObject()
        outboxMap.forEach { (t, m) ->
            val a = JSONArray()
            m.values.forEach { a.put(it.toJson()) }
            outboxJsonObj.put(t, a)
        }
        val passMeta = store.passMeta()
        val evIds = JSONArray(evidence.repo.listManifests(150).map { it.evidenceId })

        return JSONObject().apply {
            put("urls", JSONArray(ownUrls() + listOfNotNull(tailscaleIp()?.let { "http://$it:$serverPort" })))
            val hintsObj = JSONObject()
            store.allPeerUrlsSnapshot().forEach { (mid, list) -> if (mid != store.myMemberId() && list.isNotEmpty()) hintsObj.put(mid, JSONArray(list)) }
            put("peerHints", hintsObj)
            put("deviceName", store.deviceName())
            put("battery", com.neubofy.veto.utils.Utils.getBatteryLevel(appContext))
            put("loc", locObj.toString())
            put("ssid", radio.optString("ssid"))
            put("publicIp", store.getSetting("last_public_ip", ""))
            put("locked", store.isLocked)
            put("sirenOn", store.isSirenOn)
            put("guard", store.guardActive)
            put("wl", WhitelistOps.toJsonArray(store.whitelist()))
            val auditArr = JSONArray()
            store.recentAudit(80).forEach { auditArr.put(it.toJson()) }
            put("audit", auditArr)
            put("chk", JSONObject(store.checklistPackedMap()))
            put("pass", JSONObject().put("salt", passMeta.first).put("hash", passMeta.second).put("ts", passMeta.third))
            put("outbox", outboxJsonObj)
            put("directEnvs", directForPeer) // sender will pull arrays for its own memberId key
            // 中继鉴权随已签名验签同步信封投递，外层再经 AES-GCM（mediaKey）加密
            val rUrl = store.getRelayBaseUrl()
            val rTok = store.relayToken()
            if (rUrl.isNotBlank() && rTok.isNotBlank()) {
                put("relayAuth", CryptoBox.aesEncrypt(store.mediaKey(), JSONObject().put("url", rUrl).put("token", rTok).put("pin", store.relayCertSha256()).toString().toByteArray(Charsets.UTF_8)))
            }
            put("executed", JSONArray(executedRecent.toList()))
            put("evIds", evIds)
            put("evPush", pushArr)
        }
    }

    private fun processVerifiedSyncData(senderId: String, d: JSONObject) {
        val urls = ArrayList<String>()
        val uArr = d.optJSONArray("urls") ?: JSONArray()
        for (i in 0 until uArr.length()) urls.add(uArr.optString(i))
        store.learnPeerUrls(senderId, urls)
        val hintsObj = d.optJSONObject("peerHints")
        if (hintsObj != null) {
            hintsObj.keys().forEach { mid ->
                val arr = hintsObj.optJSONArray(mid) ?: JSONArray()
                val list = ArrayList<String>()
                for (i in 0 until arr.length()) list.add(arr.optString(i))
                store.learnPeerUrls(mid, list)
            }
        }

        val wlArr = d.optJSONArray("wl")
        if (wlArr != null) store.mergeRemoteWhitelistFrom(wlArr)
        val auditArr = d.optJSONArray("audit")
        if (auditArr != null) store.mergeAuditFromRemote(auditArr)

        val chkObj = d.optJSONObject("chk")
        if (chkObj != null) {
            val m = HashMap<String, Long>()
            chkObj.keys().forEach { k -> m[k] = chkObj.optLong(k) }
            store.syncChecklistFrom(m)
        }
        val passObj = d.optJSONObject("pass")
        if (passObj != null) store.mergePassMeta(passObj.optString("salt"), passObj.optString("hash"), passObj.optLong("ts", 0L))

        val executedArr = d.optJSONArray("executed")
        if (executedArr != null) pruneOutboxByExecuted(jsonArrayToStringSet(executedArr))

        // Merge relay outbox offers
        val obObj = d.optJSONObject("outbox")
        if (obObj != null) {
            synchronized(outboxLock) {
                val localOb = readOutbox()
                obObj.keys().forEach { target ->
                    val arr = obObj.optJSONArray(target) ?: JSONArray()
                    val m = localOb.getOrPut(target) { LinkedHashMap() }
                    for (i in 0 until arr.length()) {
                        try {
                            val e = CommandEnvelope.fromJson(arr.getJSONObject(i))
                            if (System.currentTimeMillis() <= e.ts + e.ttlSec * 1000L) m.putIfAbsent(e.cmdId, e)
                        } catch (_: Exception) {}
                    }
                }
                writeOutbox(localOb)
            }
        }

        // 家人同步下发中继配置：仅本机尚未配置中继地址且 AES 解密成功时写入，绝不覆盖用户手动配置
        if (store.getRelayBaseUrl().isBlank()) {
            val relayAuth = d.optString("relayAuth", "")
            if (relayAuth.isNotBlank()) {
                try {
                    val mk = store.mediaKey()
                    if (mk.isNotBlank()) {
                        val ra = JSONObject(String(CryptoBox.aesDecrypt(mk, relayAuth), Charsets.UTF_8))
                        val u = ra.optString("url", "")
                        val t = ra.optString("token", "")
                        if (u.isNotBlank() && t.isNotBlank()) {
                            store.setRelayConfig(u, t, ra.optString("pin", ""), false)
                            RelayManager.get(appContext).start()
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        // Pull direct envelopes addressed to my memberId
        val myId = store.myMemberId()
        val directObj = d.optJSONObject("directEnvs")
        if (directObj != null) {
            val arr = directObj.optJSONArray(myId)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    try {
                        val env = CommandEnvelope.fromJson(arr.getJSONObject(i))
                        if (env.action == "sync" || env.action == "task_query") continue
                        // 统一走 acceptAndDispatchEnvelope（含验签、持久重放认领、TTL 复查与 unlock 分流）
                        acceptAndDispatchEnvelope(env)
                    } catch (_: Exception) {}
                }
            }
        }

        // Accept pushed evidence bundles (offline members catch up from any peer holding copies)
        val pushArr = d.optJSONArray("evPush")
        if (pushArr != null) {
            for (i in 0 until pushArr.length()) {
                val item = pushArr.optJSONObject(i) ?: continue
                try {
                    val bytes = CryptoBox.unb64(item.optString("b64"))
                    evidence.repo.acceptZipBundle(bytes, notifyOnLocalDevice = true)
                } catch (_: Exception) {}
            }
        }

        // Update peer live info for UI cards
        val info = PeerLiveInfo(
            memberId = senderId,
            deviceName = d.optString("deviceName", store.whitelist()[senderId]?.deviceName ?: senderId.take(8)),
            lastSeenMs = System.currentTimeMillis(),
            battery = d.optInt("battery", -1),
            publicIp = d.optString("publicIp", ""),
            locked = d.optBoolean("locked", false),
            sirenOn = d.optBoolean("sirenOn", false),
            guardActive = d.optBoolean("guard", false)
        )
        try {
            val lj = JSONObject(d.optString("loc", "{}"))
            if (lj.has("lat") && lj.has("lon")) {
                info.lat = lj.optDouble("lat"); info.lon = lj.optDouble("lon"); info.accuracy = lj.optDouble("accuracy", 0.0)
            } else {
                store.liveInfo[senderId]?.let { info.lat = it.lat; info.lon = it.lon; info.accuracy = it.accuracy }
            }
        } catch (_: Exception) {}
        info.offlineAlertSent = false
        store.updateLiveInfo(info)
    }

    suspend fun runSyncRound(forceUrls: List<String> = emptyList()): Int {
        if (!store.isInFamily()) return 0
        val urls = LinkedHashSet<String>()
        urls.addAll(forceUrls)
        store.activeMembers().keys.filter { it != store.myMemberId() }.forEach { m ->
            urls.addAll(store.urlsForPeer(m))
        }
        urls.addAll(store.allKnownPeerUrls())
        val targets = urls.distinct().filter { it !in ownUrls() }.take(30)
        val okCount = AtomicInteger(0)
        // 小批并发（每批最多 5 个 async）+ 总体 25s 超时，避免 30 个离线地址串行阻塞十分钟
        withTimeoutOrNull(25_000L) {
            for (batch in targets.chunked(5)) {
                val jobs = batch.map { u ->
                    async(Dispatchers.IO) {
                        try { okCount.addAndGet(syncOneUrl(u)) } catch (_: Exception) {}
                    }
                }
                jobs.forEach { it.join() }
            }
        }
        return okCount.get()
    }

    private suspend fun syncOneUrl(u: String): Int {
        val peerMid = discoverPeerMemberId(u) ?: return 0
        if (peerMid == store.myMemberId()) return 0
        val d = buildSyncData(forPeerId = peerMid)
        val env = CommandEnvelope.createSigned(
            store.privateSeed(), store.familyId(), store.myMemberId(), peerMid,
            "sync", mapOf("data" to d.toString()), ttlSec = 120L
        )
        val r = PeerClient.post(u, "/api/v1/sync", JSONObject().put("env", env.toJson()).toString().toByteArray(), connectTimeoutMs = 3500, readTimeoutMs = 20000)
        if (r != null && r.code in 200..299) {
            try {
                val o = JSONObject(String(r.body, Charsets.UTF_8))
                if (o.optBoolean("ok") && o.has("env")) {
                    val respEnv = CommandEnvelope.fromJson(o.getJSONObject("env"))
                    if (respEnv.targetId == store.myMemberId()) {
                        val vr = EnvelopeVerifier.verify(respEnv, store.familyId(), store.myMemberId(), store.activePublicKeys())
                        if (vr is EnvelopeVerifier.Result.Ok) {
                            processVerifiedSyncData(respEnv.senderId, JSONObject(respEnv.params["data"] ?: "{}"))
                            return 1
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return 0
    }

    // ---------------- Action execution ----------------
    fun executeEnvelopeAsync(env: CommandEnvelope) {
        scope.launch {
            try {
                // 协程排队后执行前再次复查 TTL：过期指令（尤其 lock/unlock）绝不执行
                if (System.currentTimeMillis() > env.ts + env.ttlSec * 1000L) {
                    TaskRegistry.addResult(env.cmdId, "message", "指令已过期，未执行")
                    TaskRegistry.complete(env.cmdId, "expired")
                    return@launch
                }
                val summary = runAction(env.action, env.params, env.cmdId)
                TaskRegistry.addResult(env.cmdId, "message", summary)
                TaskRegistry.complete(env.cmdId, "ok")
            } catch (e: Exception) {
                TaskRegistry.addResult(env.cmdId, "message", "执行失败：" + (e.message ?: e.javaClass.simpleName))
                TaskRegistry.complete(env.cmdId, "error")
            } finally {
                markCommandExecutedLocally(env.cmdId)
            }
        }
    }

    /** 向指定成员发送签名指令的 suspend 封装（IO 线程执行，供追踪/地图模块共用），返回中文投递结果。 */
    suspend fun sendSignedActionTo(targetMemberId: String, action: String, params: Map<String, String> = emptyMap()): String =
        withContext(Dispatchers.IO) {
            if (targetMemberId.isBlank()) return@withContext "发送失败：目标成员为空"
            try {
                val (ok, taskId) = sendCommand(targetMemberId, action, params)
                if (ok) "指令已直达目标手机（任务号 $taskId）"
                else "目标手机暂未直连，指令已加密排队（任务号 $taskId，上线同步后自动送达）"
            } catch (e: Exception) {
                "发送失败：${e.message ?: "网络异常"}"
            }
        }

    suspend fun runAction(action: String, params: Map<String, String>, taskId: String): String {
        val ctx = appContext
        return when (action) {
            "lock" -> {
                LockController.engageLock(ctx, silentTrack = true)
                val s = evidence.triggerPipeline(ctx, "lock_engage", category = "lock_engage", cooldownSec = 5, force = true, includeAudioSnippet = true, taskId = taskId)
                // Start continuous tracking loop via service flag
                store.guardActive = true
                "已锁机并启动静默追踪取证：$s"
            }
            "unlock" -> {
                // 本机 UI / 内部 runAction 直解结构性关闭；网络 unlock 由 acceptAndDispatchEnvelope 转 onRemoteMemberUnlock
                "本机直解已禁用：请由家人远程签名解锁或恢复密码家人审批解锁"
            }
            "alarm_on" -> {
                LockController.setSiren(ctx, true)
                "最大音量警报已开启"
            }
            "alarm_off" -> {
                LockController.setSiren(ctx, false)
                "警报已停止（锁机保护状态保持不变）"
            }
            "locate" -> evidence.triggerPipeline(ctx, "remote_locate", category = "remote_locate_" + taskId, force = true, includeAudioSnippet = false, taskId = taskId)
            "photo" -> evidence.triggerPipeline(ctx, "remote_photo", category = "remote_photo_" + taskId, force = true, includeAudioSnippet = false, taskId = taskId)
            "audio" -> {
                val secs = (params["secs"]?.toLongOrNull() ?: 20L).coerceIn(5L, 120L)
                evidence.triggerPipeline(ctx, "remote_audio", category = "remote_audio_" + taskId, force = true, includeAudioSnippet = true, taskId = taskId, audioSecs = secs)
            }
            "status" -> {
                val st = JSONObject().apply {
                    put("deviceName", store.deviceName())
                    put("locked", store.isLocked)
                    put("guardActive", store.guardActive)
                    put("sirenOn", store.isSirenOn)
                    put("deviceOwner", LockController.isDeviceOwner(ctx))
                    put("battery", com.neubofy.veto.utils.Utils.getBatteryLevel(ctx))
                    put("sim", SimInfoReader.snapshot(ctx).summary)
                }
                TaskRegistry.addResult(taskId, "status", st.toString())
                "状态查询完成"
            }
            "arm_theft" -> {
                store.guardActive = true
                LockController.applyBaseAntiTamper(ctx)
                LockController.applyLockdownRestrictions(ctx, true)
                "防盗模式已开启"
            }
            "disarm_theft" -> {
                if (!store.isLocked) {
                    store.guardActive = false
                    LockController.applyLockdownRestrictions(ctx, false)
                    "防盗模式已关闭"
                } else "手机处于锁机状态，请先解锁"
            }
            "set_message" -> {
                store.setLockMessage(params["msg"] ?: store.lockMessage())
                if (store.isLocked) LockController.launchLockScreen(ctx)
                "锁机通报文字已更新"
            }
            "set_pass_hash" -> {
                store.mergePassMeta(params["salt"] ?: "", params["hash"] ?: "", params["ts"]?.toLongOrNull() ?: 0L)
                "家庭口令已同步更新"
            }
            "sim_baseline_update" -> {
                val fp = params["fp"] ?: SimInfoReader.currentSimFingerprint(ctx)
                store.updateSimBaseline(fp)
                "SIM 信任基线已更新"
            }
            "wipe" -> {
                val confirm = params["confirmName"] ?: ""
                if (confirm != store.deviceName()) {
                    "抹除被拒绝：确认名称不匹配（未执行抹除）"
                } else {
                    executeWipe(taskId)
                }
            }
            "locate_only" -> {
                com.neubofy.veto.family.track.StealthTrackManager.locateOnly(ctx)
            }
            "track_start" -> {
                com.neubofy.veto.family.track.StealthTrackManager.startTrackingLocal(ctx, params)
            }
            "track_stop" -> {
                com.neubofy.veto.family.track.StealthTrackManager.stopTracking(ctx)
            }
            "map_cfg" -> {
                val mapKey = params["mapKey"]?.trim() ?: ""
                val secCode = params["secCode"]?.trim() ?: ""
                if (mapKey.isNotEmpty()) store.putSetting("map_js_key", mapKey)
                if (secCode.isNotEmpty()) store.putSetting("map_js_security_code", secCode)
                "地图服务配置已接收"
            }
            else -> "未知指令：$action"
        }
    }

    private suspend fun executeWipe(taskId: String): String {
        val ctx = appContext
        store.audit("wipe_start", "收到二次确认通过的远程抹除指令，准备抹除设备", store.myMemberId(), store.deviceName())
        OutboundNotifiers.sendWebhook(store, "防盗抹除已启动", "设备 ${store.deviceName()} 正在执行远程抹除", "wipe_now", force = true)
        // Pre-wipe location bursts to family (3 bursts)
        repeat(3) {
            try { evidence.quickLocationReport(ctx, "pre_wipe_burst") } catch (_: Exception) {}
            delay(1200L)
        }
        SirenService.stop(ctx)
        delay(800L)
        return try {
            val dpm = LockController.dpm(ctx)
            if (!LockController.isAdminActive(ctx)) return "抹除失败：设备管理员未激活"
            TaskRegistry.complete(taskId, "ok")
            TaskRegistry.addResult(taskId, "message", "已发起恢复出厂抹除（wipeData）")
            Thread {
                try {
                    Thread.sleep(600L)
                    dpm.wipeData(DevicePolicyManager.WIPE_EXTERNAL_STORAGE)
                } catch (_: Exception) {
                    try { dpm.wipeData(0) } catch (_: Exception) {}
                }
            }.start()
            "已下发恢复出厂抹除命令"
        } catch (e: Exception) {
            "抹除失败：" + (e.message ?: "unknown")
        }
    }

    companion object {
        @Volatile private var instance: FamilyEngine? = null
        fun get(ctx: Context): FamilyEngine =
            instance ?: synchronized(this) { instance ?: FamilyEngine(ctx.applicationContext).also { instance = it } }
    }
}
