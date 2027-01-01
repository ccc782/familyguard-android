package com.neubofy.veto.family.core

import android.content.Context
import android.content.SharedPreferences
import com.neubofy.veto.family.crypto.CryptoBox
import com.neubofy.veto.family.net.RelayUrlRules
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

data class PeerLiveInfo(
    val memberId: String,
    var deviceName: String = "",
    var lastSeenMs: Long = 0L,
    var battery: Int = -1,
    var lat: Double? = null,
    var lon: Double? = null,
    var accuracy: Double? = null,
    var publicIp: String = "",
    var locked: Boolean = false,
    var sirenOn: Boolean = false,
    var guardActive: Boolean = false,
    var lastReportTs: Long = 0L,
    var offlineAlertSent: Boolean = false
)

class FamilyStore private constructor(private val appContext: Context) {
    private val prefs: SharedPreferences = appContext.getSharedPreferences("family_main_prefs", Context.MODE_PRIVATE)
    private val dpPrefs: SharedPreferences =
        appContext.createDeviceProtectedStorageContext().getSharedPreferences("family_dp_prefs", Context.MODE_PRIVATE)

    /** 暴露 DP prefs 供中继 Outbox / 恢复密码门读写（JVM 签名 dpPrefs() 与属性 getter getDpPrefs() 不冲突）。 */
    fun dpPrefs(): SharedPreferences = dpPrefs

    private val versionCounter = AtomicLong(System.currentTimeMillis())
    private val wlLock = Any()
    private var replayBookCache: ReplayBook? = null

    val liveInfo: MutableMap<String, PeerLiveInfo> = LinkedHashMap()

    fun isUserUnlockedNow(): Boolean = try {
        val um = appContext.getSystemService(android.content.Context.USER_SERVICE) as android.os.UserManager
        um.isUserUnlocked
    } catch (_: Exception) { true }

    private fun cePrefsSafe(): SharedPreferences? =
        if (isUserUnlockedNow()) prefs else null

    init {
        // Restore last known peer snapshots for UI continuity (only after credential storage unlocked)
        if (isUserUnlockedNow()) try {
        val sp = prefs.getString("peer_live_json", null)
        if (sp != null) {
            try {
                val o = JSONObject(sp)
                o.keys().forEach { k ->
                    val j = o.getJSONObject(k)
                    liveInfo[k] = PeerLiveInfo(
                        memberId = k, deviceName = j.optString("deviceName"), lastSeenMs = j.optLong("lastSeenMs", 0L),
                        battery = j.optInt("battery", -1),
                        lat = if (j.isNull("lat")) null else j.optDouble("lat"),
                        lon = if (j.isNull("lon")) null else j.optDouble("lon"),
                        accuracy = if (j.isNull("accuracy")) null else j.optDouble("accuracy"),
                        publicIp = j.optString("publicIp"), locked = j.optBoolean("locked", false),
                        sirenOn = j.optBoolean("sirenOn", false), guardActive = j.optBoolean("guardActive", false),
                        lastReportTs = j.optLong("lastReportTs", 0L)
                    )
                }
            } catch (_: Exception) {}
        }
        } catch (_: Exception) {}
    }

    fun myMemberId(): String {
        var id = prefs.getString("my_member_id", null)
        if (id.isNullOrBlank()) {
            id = "M_" + CryptoBox.randomToken(8)
            prefs.edit().putString("my_member_id", id).apply()
        }
        return id
    }

    fun deviceName(): String = prefs.getString("device_name", null) ?: defaultDeviceName()
    fun setDeviceName(n: String) { prefs.edit().putString("device_name", n.take(40)).apply() }
    private fun defaultDeviceName(): String =
        (android.os.Build.MANUFACTURER + "-" + android.os.Build.MODEL).replace(Regex("[\\s/]"), "-").take(24)

    fun familyId(): String = prefs.getString("family_id", "") ?: ""
    fun familyName(): String = prefs.getString("family_name", "未加入家庭") ?: "未加入家庭"
    fun isInFamily(): Boolean = familyId().isNotBlank()

    fun getOrCreateIdentity(): Pair<String, String> {
        val enc = prefs.getString("enc_seed", null)
        if (enc != null) {
            try {
                val seed = String(KeystoreBox.decryptB64(enc), Charsets.US_ASCII)
                return Pair(CryptoBox.pubFromSeedB64(seed), seed)
            } catch (_: Exception) {}
        }
        val kp = CryptoBox.generateEd25519()
        prefs.edit().putString("enc_seed", KeystoreBox.encryptB64(kp.seedB64.toByteArray(Charsets.US_ASCII))).apply()
        prefs.edit().putString("pub_b64", kp.pubB64).apply()
        return Pair(kp.pubB64, kp.seedB64)
    }

    fun pubKey(): String = getOrCreateIdentity().first
    fun privateSeed(): String = getOrCreateIdentity().second

    fun mediaKey(): String {
        val enc = prefs.getString("enc_media_key", null)
        if (enc != null) {
            try { return String(KeystoreBox.decryptB64(enc), Charsets.US_ASCII) } catch (_: Exception) {}
        }
        return ""
    }

    private fun setMediaKey(k: String) {
        prefs.edit().putString("enc_media_key", KeystoreBox.encryptB64(k.toByteArray(Charsets.US_ASCII))).apply()
    }

    fun port(): Int = prefs.getInt("server_port", 18765)
    fun setPort(p: Int) { prefs.edit().putInt("server_port", p).apply() }

    fun createFamily(name: String, passcode: String) = createFamilyInternal(name, passcode)

    /** Create a new family while keeping the already-configured passcode hash untouched. */
    fun createFamilyKeepPasscode(name: String) = createFamilyInternal(name, null)

    private fun createFamilyInternal(name: String, passcode: String?) {
        val pub = pubKey()
        val myId = myMemberId()
        val fid = "F_" + CryptoBox.randomToken(10)
        val media = CryptoBox.generateMediaKeyB64()
        val rec = MemberRecord.signedRecord(myId, deviceName(), pub, versionCounter.incrementAndGet(), false, myId, privateSeed(), pub)
        setMediaKey(media)
        prefs.edit().putString("family_id", fid).putString("family_name", name.take(30))
            .putString("whitelist_json", JSONObject().put("m", WhitelistOps.toJsonArray(mapOf(myId to rec))).toString())
            .apply()
        if (passcode != null) setPasscodeLocal(passcode)
        seedTrustedSimIfNeeded()
        audit("family_create", "创建家庭「$name」，本机为首个成员", "all", "本机")
    }

    /** For the very first member before any other device exists, self is trusted by definition. */
    fun adoptJoinedFamily(
        familyId: String, familyName: String,
        records: Map<String, MemberRecord>, mediaKeyB64: String,
        passSalt: String, passHash: String
    ) {
        val myId = myMemberId()
        val pub = pubKey()
        val selfRec = MemberRecord.signedRecord(myId, deviceName(), pub, versionCounter.incrementAndGet(), false, myId, privateSeed(), pub)
        // Joining device must self-authorize entry? Remote merge requires editor in activePubs.
        // So add self entry with editor = inviter not possible from self; we allow local self record and whitelist merge
        // keeps editor check for subsequent remote entries via inviter-signed chain. We store self under inviter endorsement below:
        val merged = HashMap(records)
        merged[myId] = selfRec
        setMediaKey(mediaKeyB64)
        prefs.edit().putString("family_id", familyId).putString("family_name", familyName)
            .putString("whitelist_json", WhitelistOps.toJsonArray(merged).toString()).apply()
        dpPrefs.edit().putString("pass_salt", passSalt).putString("pass_hash", passHash)
            .putInt("pass_fail", 0).putLong("pass_until", 0L).apply()
        audit("family_join", "加入家庭「$familyName」", familyId, deviceName())
    }

    /**
     * For remote merges we also allow self entries whose signature is self-signed and memberId==selfMemberId.
     */
    fun mergeRemoteWhitelistFrom(jsonArr: JSONArray): Int {
        val incoming = WhitelistOps.fromJsonArray(jsonArr)
        val myId = myMemberId()
        val selfPub = pubKey()
        val filtered = incoming.filterValues { r ->
            // Prevent strangers from forging our self entry
            if (r.memberId == myId) r.pubKeyB64 == selfPub && r.editorId == myId else true
        }
        val local = whitelist()
        val (mergedRaw, _) = WhitelistOps.merge(local, filtered.values, myId)
        // Also preserve self entry and locally known records that were signed by us during join
        val out = HashMap(mergedRaw)
        val selfLocal = local[myId]
        if (selfLocal != null) out[myId] = selfLocal
        // For entries created by ourselves (local edits), keep them
        local.values.filter { it.editorId == myId }.forEach { lr ->
            val cur = out[lr.memberId]
            if (cur == null || lr.version > cur.version) out[lr.memberId] = lr
        }
        saveWhitelist(out)
        return filtered.size
    }

    private fun saveWhitelist(wl: Map<String, MemberRecord>) {
        val obj = JSONObject().put("m", WhitelistOps.toJsonArray(wl))
        prefs.edit().putString("whitelist_json", obj.toString()).apply()
    }

    fun whitelist(): Map<String, MemberRecord> = synchronized(wlLock) {
        val ce = cePrefsSafe() ?: return emptyMap()
        val s = ce.getString("whitelist_json", null) ?: return emptyMap()
        try {
            val o = JSONObject(s)
            if (o.has("m")) WhitelistOps.fromJsonArray(o.getJSONArray("m")) else WhitelistOps.fromJsonArray(JSONArray(s))
        } catch (_: Exception) { emptyMap() }
    }

    fun activeMembers(): Map<String, MemberRecord> = whitelist().values.filter { !it.removed }.associateBy { it.memberId }
    fun activePublicKeys(): Map<String, String> = activeMembers().mapValues { it.value.pubKeyB64 }

    fun updateMemberDeviceName(memberId: String, newName: String) {
        if (newName.isBlank()) return
        val local = HashMap(whitelist())
        val rec = local[memberId] ?: return
        val updated = MemberRecord.signedRecord(
            rec.memberId, newName.take(40), rec.pubKeyB64, WhitelistOps.nextVersion(local), false,
            myMemberId(), privateSeed(), pubKey()
        )
        local[memberId] = updated
        saveWhitelist(local)
    }

    fun removeMember(memberIdToRemove: String) {
        if (memberIdToRemove == myMemberId()) return // use local leaveFamily UI instead
        val local = HashMap(whitelist())
        val rec = local[memberIdToRemove] ?: return
        val tomb = MemberRecord.signedRecord(
            rec.memberId, rec.deviceName, rec.pubKeyB64, WhitelistOps.nextVersion(local), true,
            myMemberId(), privateSeed(), pubKey()
        )
        local[memberIdToRemove] = tomb
        saveWhitelist(local)
        audit("whitelist_remove", "将成员 ${rec.deviceName} 移出家庭", memberIdToRemove, deviceName())
    }

    fun leaveFamilyLocal() {
        prefs.edit().remove("family_id").remove("family_name").remove("whitelist_json").apply()
        audit("family_leave", "本机本地退出家庭", myMemberId(), deviceName())
    }

    // ---- Family passcode (stored in Device Protected Storage so pre-unlock lock screen can verify) ----
    fun verifyPasscodeLocal(plain: String): PasscodeGate.Result {
        val salt = dpPrefs.getString("pass_salt", null) ?: ""
        val hash = dpPrefs.getString("pass_hash", null) ?: ""
        if (salt.isBlank() || hash.isBlank()) return PasscodeGate.Result.Wrong(5)
        val gate = PasscodeGate(salt, hash, dpPrefs.getInt("pass_fail", 0), dpPrefs.getLong("pass_until", 0L))
        val r = gate.verify(plain)
        dpPrefs.edit().putInt("pass_fail", gate.failCount).putLong("pass_until", gate.lockedUntilMs).apply()
        return r
    }

    private fun setPasscodeLocal(plain: String) {
        val salt = CryptoBox.newSaltB64()
        val hash = CryptoBox.pbkdf2Hash(plain, salt)
        val ts = System.currentTimeMillis()
        dpPrefs.edit().putString("pass_salt", salt).putString("pass_hash", hash)
            .putInt("pass_fail", 0).putLong("pass_until", 0L).putLong("pass_ts", ts).apply()
    }

    fun changePasscodeLocal(plain: String) {
        setPasscodeLocal(plain)
        audit("passcode_change", "本机更新了家庭口令", "family", deviceName())
    }

    fun passMeta(): Triple<String, String, Long> =
        Triple(dpPrefs.getString("pass_salt", "") ?: "", dpPrefs.getString("pass_hash", "") ?: "", dpPrefs.getLong("pass_ts", 0L))

    fun mergePassMeta(salt: String, hash: String, ts: Long) {
        if (salt.isBlank() || hash.isBlank() || ts <= dpPrefs.getLong("pass_ts", 0L)) return
        dpPrefs.edit().putString("pass_salt", salt).putString("pass_hash", hash)
            .putLong("pass_ts", ts).putInt("pass_fail", 0).putLong("pass_until", 0L).apply()
    }

    // ---- Lock & guard flags in Device Protected Storage ----
    var isLocked: Boolean
        get() = dpPrefs.getBoolean("locked", false)
        set(v) { dpPrefs.edit().putBoolean("locked", v).commit() }

    var isSirenOn: Boolean
        get() = dpPrefs.getBoolean("siren_on", false)
        set(v) { dpPrefs.edit().putBoolean("siren_on", v).apply() }

    var guardActive: Boolean
        get() = dpPrefs.getBoolean("guard_active", false)
        set(v) { dpPrefs.edit().putBoolean("guard_active", v).apply() }

    fun lockMessage(): String = dpPrefs.getString("lock_msg", defaultLockMsg()) ?: defaultLockMsg()
    fun setLockMessage(m: String) { dpPrefs.edit().putString("lock_msg", m.take(300)).apply() }
    private fun defaultLockMsg(): String =
        "本手机已丢失，现已被远程锁定保护。请拾到者立即联系失主归还，必有酬谢！当前位置与现场影像已同步上传家庭安全中心。"

    fun contactPhones(): String = getSetting("contact_phones", "")
    fun setContactPhones(s: String) {
        putSetting("contact_phones", s)
        try { prefs.edit().putString("contact_phones", s).apply() } catch (_: Exception) {}
    }

    // ---- SIM baseline & trusted Wi-Fi ----
    fun seedTrustedSimIfNeeded() {
        if (!prefs.getBoolean("sim_seeded", false)) {
            val fp = SimInfoReader.currentSimFingerprint(appContext)
            prefs.edit().putStringSet("trusted_sims", mutableSetOf(fp)).putBoolean("sim_seeded", true).apply()
        }
    }

    fun isTrustedSim(fp: String): Boolean = prefs.getStringSet("trusted_sims", emptySet())?.contains(fp) ?: false
    fun updateSimBaseline(fp: String) { prefs.edit().putStringSet("trusted_sims", mutableSetOf(fp)).apply() }

    fun trustedWifi(): Set<String> = prefs.getStringSet("trusted_wifi", emptySet()) ?: emptySet()
    fun addTrustedWifi(key: String) {
        val s = HashSet(prefs.getStringSet("trusted_wifi", emptySet()) ?: emptySet())
        s.add(key)
        prefs.edit().putStringSet("trusted_wifi", s).apply()
    }

    // ---- Peer URLs & hints ----
    fun manualUrls(): MutableSet<String> = HashSet(prefs.getStringSet("manual_urls", emptySet()) ?: emptySet())
    fun addManualUrl(url: String) {
        val u = normalizeUrl(url) ?: return
        val s = manualUrls().apply { add(u) }
        prefs.edit().putStringSet("manual_urls", s).apply()
    }

    fun learnPeerUrls(memberId: String, urls: List<String>) {
        val clean = urls.mapNotNull { normalizeUrl(it) }
        if (clean.isEmpty() || memberId == myMemberId()) return
        val all = loadPeerUrlsMap()
        val existing = LinkedHashSet(all[memberId] ?: emptyList())
        val addedNew = clean.filter { !existing.contains(it) }
        // 新学到的 URL 放最前并保持 LinkedHashSet 插入序，避免换 Wi-Fi 后新 IP 被 take(8) 随机淘汰
        val merged = LinkedHashSet<String>()
        merged.addAll(clean)
        merged.addAll(existing)
        all[memberId] = ArrayList(merged.take(8))
        savePeerUrlsMap(all)
        if (addedNew.isNotEmpty()) persistPeerLive()
    }

    private fun loadPeerUrlsMap(): MutableMap<String, MutableList<String>> {
        val s = prefs.getString("peer_urls_map", "{}") ?: "{}"
        val out = HashMap<String, MutableList<String>>()
        try {
            val o = JSONObject(s)
            o.keys().forEach { k ->
                val arr = o.optJSONArray(k) ?: JSONArray()
                val l = ArrayList<String>()
                for (i in 0 until arr.length()) l.add(arr.optString(i))
                out[k] = l
            }
        } catch (_: Exception) {}
        return out
    }

    private fun savePeerUrlsMap(m: Map<String, List<String>>) {
        val o = JSONObject()
        m.forEach { (k, v) -> o.put(k, JSONArray(v)) }
        prefs.edit().putString("peer_urls_map", o.toString()).apply()
    }

    fun urlsForPeer(memberId: String): List<String> {
        val map = loadPeerUrlsMap()[memberId] ?: emptyList()
        val ordered = LinkedHashSet<String>()
        ordered.addAll(map)
        ordered.addAll(manualUrls())
        return ordered.toList()
    }

    fun allPeerUrlsSnapshot(): Map<String, List<String>> {
        val m = loadPeerUrlsMap()
        val out = HashMap<String, List<String>>()
        m.forEach { (k, v) -> out[k] = v.toList() }
        return out
    }

    fun allKnownPeerUrls(): Set<String> {
        val all = LinkedHashSet<String>()
        loadPeerUrlsMap().values.forEach { all.addAll(it) }
        all.addAll(manualUrls())
        return all
    }

    fun normalizeUrl(raw: String): String? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
        if (!s.matches(Regex("^https?://[A-Za-z0-9._-]+(:[0-9]{2,5})?$"))) return null
        return s.removeSuffix("/")
    }

    // ---- Live peer status ----
    @Synchronized
    fun updateLiveInfo(info: PeerLiveInfo) {
        liveInfo[info.memberId] = info
        persistPeerLive()
    }

    private fun persistPeerLive() {
        try {
            val o = JSONObject()
            liveInfo.forEach { (k, v) ->
                o.put(k, JSONObject().apply {
                    put("deviceName", v.deviceName); put("lastSeenMs", v.lastSeenMs); put("battery", v.battery)
                    if (v.lat != null) put("lat", v.lat) else put("lat", JSONObject.NULL)
                    if (v.lon != null) put("lon", v.lon) else put("lon", JSONObject.NULL)
                    if (v.accuracy != null) put("accuracy", v.accuracy) else put("accuracy", JSONObject.NULL)
                    put("publicIp", v.publicIp); put("locked", v.locked); put("sirenOn", v.sirenOn)
                    put("guardActive", v.guardActive); put("lastReportTs", v.lastReportTs)
                })
            }
            prefs.edit().putString("peer_live_json", o.toString()).apply()
        } catch (_: Exception) {}
    }

    // ---- Replay guard ----
    // 每次认领立即写 DP replay_book_v1 且 commit() 成功才算认领成功，杜绝进程重启后窗口内重放
    @Synchronized
    fun claimCmdOnce(senderId: String, cmdId: String, retainUntilMs: Long = 0L): Boolean {
        val current = replayBookCache ?: loadReplayBook().also { replayBookCache = it }
        val nowMs = System.currentTimeMillis()
        val window = if (retainUntilMs > 0L) retainUntilMs else nowMs + 3_600_000L
        val candidate = ReplayBook(current.snapshot())
        if (!candidate.claim(senderId, cmdId, window, nowMs)) return false
        val json = JSONObject()
        candidate.snapshot().forEach { (k, v) -> json.put(k, v) }
        val committed = dpPrefs.edit().putString("replay_book_v1", json.toString()).commit()
        if (committed) replayBookCache = candidate
        return committed
    }

    private fun loadReplayBook(): ReplayBook {
        val raw = dpPrefs.getString("replay_book_v1", null) ?: return ReplayBook()
        return try {
            val o = JSONObject(raw)
            val map = HashMap<String, Long>()
            o.keys().forEach { k -> map[k] = o.optLong(k, 0L) }
            ReplayBook(map)
        } catch (_: Exception) {
            ReplayBook()
        }
    }

    // ---- Public relay config (token only in CE Keystore-encrypted, never mirrored to DP) ----
    fun getRelayBaseUrl(): String = getSetting("relay_url", "")

    fun setRelayConfig(baseUrl: String, token: String, certSha256: String, allowInsecureHttp: Boolean) {
        val trimmedUrl = baseUrl.trim()
        val normalizedUrl = if (trimmedUrl.isEmpty()) "" else
            (RelayUrlRules.normalize(trimmedUrl, allowInsecureHttp)
                ?: throw IllegalArgumentException("非法的中继服务地址或协议不被允许: $trimmedUrl"))
        putSetting("relay_url", normalizedUrl)
        putSetting("relay_cert_sha256", certSha256.trim().lowercase())
        putSetting("allow_insecure_relay_http", if (allowInsecureHttp) "1" else "0")
        if (token.trim().isNotEmpty()) {
            val encrypted = KeystoreBox.encryptB64(token.toByteArray(Charsets.UTF_8))
            prefs.edit().putString("enc_relay_token", encrypted).commit()
        }
    }

    fun relayToken(): String {
        val enc = prefs.getString("enc_relay_token", "") ?: ""
        if (enc.isEmpty()) return ""
        return try {
            String(KeystoreBox.decryptB64(enc), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    fun relayCertSha256(): String = getSetting("relay_cert_sha256", "")

    fun allowInsecureRelayHttp(): Boolean = getSetting("allow_insecure_relay_http", "0") == "1"

    // ---- Audit log (self-signed syncable entries) ----
    data class AuditItem(val id: String, val ts: Long, val actorName: String, val targetName: String, val kind: String, val summary: String) {
        fun toJson() = JSONObject().apply {
            put("id", id); put("ts", ts); put("actorName", actorName)
            put("targetName", targetName); put("kind", kind); put("summary", summary)
        }
        companion object {
            fun fromJson(o: JSONObject) = AuditItem(
                o.optString("id"), o.optLong("ts"), o.optString("actorName"),
                o.optString("targetName"), o.optString("kind"), o.optString("summary")
            )
        }
    }

    private val auditFile: File get() = File(appContext.filesDir, "family_audit.jsonl")
    private val auditLock = Any()

    fun audit(kind: String, summary: String, targetId: String, actorName: String) {
        val item = AuditItem(CryptoBox.randomToken(10), System.currentTimeMillis(), actorName, targetId, kind, summary)
        synchronized(auditLock) {
            try { auditFile.appendText(item.toJson().toString() + "\n", Charsets.UTF_8) } catch (_: Exception) {}
            if (auditFile.length() > 3_000_000) {
                val lines = auditFile.readLines().takeLast(1000)
                auditFile.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
            }
        }
        // 同步写入 SQLCipher 加密库：明文 jsonl 仅作快速读取，加密库承载长期取证记录
        runCatching { SecureEventStore.recordEvent(appContext, kind, summary, targetId, actorName) }
    }

    fun recentAudit(max: Int = 200): List<AuditItem> = synchronized(auditLock) {
        if (!auditFile.exists()) return emptyList()
        val out = ArrayList<AuditItem>()
        try {
            auditFile.readLines().takeLast(max * 2).forEach { line ->
                try { out.add(AuditItem.fromJson(JSONObject(line))) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        out.distinctBy { it.id }.sortedBy { it.ts }.takeLast(max)
    }

    fun mergeAuditFromRemote(arr: JSONArray) {
        val existingIds = recentAudit(3000).map { it.id }.toHashSet()
        synchronized(auditLock) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank() || existingIds.contains(id)) continue
                try {
                    val item = AuditItem.fromJson(o)
                    auditFile.appendText(item.toJson().toString() + "\n", Charsets.UTF_8)
                    existingIds.add(id)
                } catch (_: Exception) {}
            }
        }
    }

    // ---- Golden-hour shared checklist ----
    fun checklistState(): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        val s = prefs.getString("checklist_ts", "{}") ?: "{}"
        try {
            val o = JSONObject(s)
            o.keys().forEach { k -> out[k] = o.optLong(k, 0L) }
        } catch (_: Exception) {}
        return out
    }

    fun isChecklistDone(key: String): Boolean = prefs.getBoolean("chk_" + key.hashCode(), false)

    fun checklistMap(): Map<String, Boolean> {
        val out = LinkedHashMap<String, Boolean>()
        DEFAULT_CHECKLIST_KEYS.forEach { out[it] = prefs.getBoolean("chk_" + it.hashCode(), false) }
        return out
    }

    fun setChecklistItem(key: String, done: Boolean) {
        prefs.edit().putBoolean("chk_" + key.hashCode(), done).putLong("chk_ts_" + key.hashCode(), System.currentTimeMillis()).apply()
    }

    fun syncChecklistFrom(remote: Map<String, Long>) {
        // Encode done+ts as timestamp of last change; store ts*2 + flag in a separate numeric map
        val edited = prefs.edit()
        val map = readChecklistPacked().toMutableMap()
        remote.forEach { (k, packed) ->
            if (packed > (map[k] ?: 0L)) map[k] = packed
        }
        map.forEach { (k, packed) ->
            val done = (packed % 2L) == 1L
            edited.putLong("chkpack_$k", packed).putBoolean("chk_" + k.hashCode(), done)
        }
        edited.putString("checklist_packed", JSONObject(map).toString())
        edited.apply()
    }

    private fun readChecklistPacked(): Map<String, Long> {
        val o = prefs.getString("checklist_packed", "{}") ?: "{}"
        val out = HashMap<String, Long>()
        try {
            val jo = JSONObject(o)
            jo.keys().forEach { k -> out[k] = jo.optLong(k, 0L) }
        } catch (_: Exception) {}
        return out
    }

    fun checklistPackedMap(): Map<String, Long> = readChecklistPacked()

    fun packChecklistChange(key: String, done: Boolean): Long {
        val ts = System.currentTimeMillis() * 2L + (if (done) 1L else 0L)
        val m = readChecklistPacked().toMutableMap()
        m[key] = ts
        prefs.edit().putString("checklist_packed", JSONObject(m).toString())
            .putLong("chkpack_$key", ts).putBoolean("chk_" + key.hashCode(), done).apply()
        return ts
    }

    fun markCleanShutdown() {
        dpPrefs.edit().putBoolean("clean_shutdown", true).apply()
    }

    fun markRuntimeActive(bootId: String) {
        dpPrefs.edit().putBoolean("clean_shutdown", false).putString("last_boot_id", bootId).commit()
    }

    fun readCleanShutdownFlag(): Boolean = dpPrefs.getBoolean("clean_shutdown", true)
    fun readStoredBootId(): String? = dpPrefs.getString("last_boot_id", null)

    // Generic settings (SMTP, webhook, server, phone alert numbers, BLE MAC)
    fun getSetting(key: String, def: String = ""): String {
        val ce = cePrefsSafe()
        if (ce != null) {
            try {
                val v = ce.getString("set_" + key, null)
                if (v != null) return v
            } catch (_: Exception) {}
        }
        return try { dpPrefs.getString("set_" + key, def) ?: def } catch (_: Exception) { def }
    }
    fun putSetting(key: String, value: String) {
        try { dpPrefs.edit().putString("set_" + key, value).apply() } catch (_: Exception) {}
        try { cePrefsSafe()?.edit()?.putString("set_" + key, value)?.apply() } catch (_: Exception) {}
    }

    /** Mirror lock-critical settings into device-protected storage so pre-unlock lock screen & rules can read them. */
    fun mirrorLockSettingsToDp() {
        try {
            for (k in listOf("contact_phones", "sim_lock_auto", "continuous_audio_enabled", "custom_evidence_server")) {
                val v = prefs.getString("set_" + k, null) ?: prefs.getString(k, null)
                if (v != null) dpPrefs.edit().putString("set_" + k, v).apply()
            }
            // legacy non-set_ prefixed contact_phones
            val legacyPhones = prefs.getString("contact_phones", null)
            if (!legacyPhones.isNullOrBlank()) dpPrefs.edit().putString("set_contact_phones", legacyPhones).apply()
        } catch (_: Exception) {}
    }

    companion object {
        val DEFAULT_CHECKLIST_KEYS = listOf(
            "call_self_check_nearby", "lock_protect_trace", "freeze_pay_wechat_alipay", "police_110_imei",
            "change_email_password", "change_wechat_bank_pwd", "kick_unknown_sessions", "beware_fishing_sms",
            "sim_freeze_last_step", "check_bank_bills", "report_imei_police_station"
        )

        @Volatile private var instance: FamilyStore? = null
        fun get(ctx: Context): FamilyStore =
            instance ?: synchronized(this) { instance ?: FamilyStore(ctx.applicationContext).also { instance = it } }
    }
}
