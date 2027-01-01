package com.neubofy.veto.family.core

import com.neubofy.veto.family.crypto.CryptoBox
import org.json.JSONArray
import org.json.JSONObject

object Canon {
    /** Length-prefix in UTF-8 bytes so Chinese text and delimiters never collide across Kotlin and Python. */
    fun pack(fields: List<String>): String {
        val sb = StringBuilder()
        for (f in fields) {
            val n = f.toByteArray(Charsets.UTF_8).size
            sb.append(n).append(':').append(f)
        }
        return sb.toString()
    }

    fun packParams(params: Map<String, String>): String {
        val fields = ArrayList<String>()
        params.keys.sorted().forEach { k ->
            fields.add(k)
            fields.add(params[k] ?: "")
        }
        return pack(fields)
    }
}

data class CommandEnvelope(
    val familyId: String,
    val senderId: String,
    val targetId: String,
    val cmdId: String,
    val action: String,
    val params: Map<String, String>,
    val ts: Long,
    val ttlSec: Long,
    val nonce: String,
    val signature: String
) {
    fun canonical(): String = Canon.pack(
        listOf("FCMD1", familyId, senderId, targetId, cmdId, action, ts.toString(), ttlSec.toString(), nonce, Canon.packParams(params))
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("familyId", familyId)
        put("senderId", senderId)
        put("targetId", targetId)
        put("cmdId", cmdId)
        put("action", action)
        put("params", JSONObject(params))
        put("ts", ts)
        put("ttlSec", ttlSec)
        put("nonce", nonce)
        put("signature", signature)
    }

    companion object {
        fun createSigned(
            seedB64: String, familyId: String, senderId: String, targetId: String,
            action: String, params: Map<String, String>, ttlSec: Long = 300L,
            nowMs: Long = System.currentTimeMillis(), nonce: String = CryptoBox.randomToken(12)
        ): CommandEnvelope {
            val cmdId = CryptoBox.randomToken(12)
            val ts = nowMs
            val draft = CommandEnvelope(familyId, senderId, targetId, cmdId, action, params, ts, ttlSec, nonce, "")
            val sig = CryptoBox.signString(seedB64, draft.canonical())
            return draft.copy(signature = sig)
        }

        fun fromJson(o: JSONObject): CommandEnvelope {
            val p = HashMap<String, String>()
            val pj = o.optJSONObject("params") ?: JSONObject()
            pj.keys().forEach { k -> p[k] = pj.optString(k, "") }
            return CommandEnvelope(
                familyId = o.optString("familyId"),
                senderId = o.optString("senderId"),
                targetId = o.optString("targetId"),
                cmdId = o.optString("cmdId"),
                action = o.optString("action"),
                params = p,
                ts = o.optLong("ts", 0L),
                ttlSec = o.optLong("ttlSec", 0L),
                nonce = o.optString("nonce"),
                signature = o.optString("signature")
            )
        }
    }
}

object EnvelopeVerifier {
    private val usedCmdIds = LinkedHashMap<String, Long>()

    sealed class Result {
        object Ok : Result()
        data class Reject(val reason: String) : Result()
    }

    private val cmdIdPattern = Regex("^[A-Za-z0-9_-]{8,64}$")
    private val noncePattern = Regex("^[A-Za-z0-9_-]{12,64}$")

    @Synchronized
    fun verify(
        env: CommandEnvelope,
        myFamilyId: String,
        myMemberId: String,
        activePublicKeysById: Map<String, String>,
        nowMs: Long = System.currentTimeMillis(),
        allowSyncRelay: Boolean = false,
        checkReplay: Boolean = true
    ): Result {
        if (env.familyId != myFamilyId) return Result.Reject("family_mismatch")
        val okTarget = env.targetId == myMemberId || (allowSyncRelay && (env.targetId == "*" || env.targetId == "family_broadcast"))
        if (!okTarget) return Result.Reject("wrong_target")
        if (env.ttlSec !in 1L..86400L) return Result.Reject("invalid_ttl")
        if (!cmdIdPattern.matches(env.cmdId)) return Result.Reject("invalid_cmd_id")
        if (!noncePattern.matches(env.nonce)) return Result.Reject("invalid_nonce")
        val pub = activePublicKeysById[env.senderId] ?: return Result.Reject("sender_not_in_whitelist")
        val nowSec = nowMs / 1000L
        val tsSec = env.ts / 1000L
        val ageSec = nowSec - tsSec
        if (ageSec < -120L || ageSec > env.ttlSec) return Result.Reject("expired_or_clock_skew age=${ageSec}s")
        if (!CryptoBox.verifyString(pub, env.canonical(), env.signature)) return Result.Reject("bad_signature")

        if (checkReplay) {
            val key = env.senderId + ":" + env.cmdId
            cleanup(nowMs)
            if (usedCmdIds.containsKey(key)) return Result.Reject("replay_duplicate")
            usedCmdIds[key] = nowMs
        }
        return Result.Ok
    }

    private fun cleanup(nowMs: Long) {
        val cutoff = nowMs - 3_600_000L
        val it = usedCmdIds.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value < cutoff) it.remove()
        }
        if (usedCmdIds.size > 20_000) {
            val drop = usedCmdIds.keys.take(5_000)
            drop.forEach { usedCmdIds.remove(it) }
        }
    }
}

data class MemberRecord(
    val memberId: String,
    val deviceName: String,
    val pubKeyB64: String,
    val version: Long,
    val removed: Boolean,
    val editorId: String,
    val editorPubB64: String,
    val ts: Long,
    val signature: String
) {
    fun canonical(): String = Canon.pack(
        listOf("MEM1", memberId, deviceName, pubKeyB64, version.toString(), if (removed) "1" else "0", editorId, editorPubB64, ts.toString())
    )

    fun isSignatureValid(): Boolean = CryptoBox.verifyString(editorPubB64, canonical(), signature)

    fun toJson(): JSONObject = JSONObject().apply {
        put("memberId", memberId)
        put("deviceName", deviceName)
        put("pubKeyB64", pubKeyB64)
        put("version", version)
        put("removed", removed)
        put("editorId", editorId)
        put("editorPubB64", editorPubB64)
        put("ts", ts)
        put("signature", signature)
    }

    companion object {
        fun signedRecord(
            memberId: String, deviceName: String, pubKeyB64: String,
            version: Long, removed: Boolean,
            editorId: String, editorSeedB64: String, editorPubB64: String,
            ts: Long = System.currentTimeMillis()
        ): MemberRecord {
            val draft = MemberRecord(memberId, deviceName, pubKeyB64, version, removed, editorId, editorPubB64, ts, "")
            return draft.copy(signature = CryptoBox.signString(editorSeedB64, draft.canonical()))
        }

        fun fromJson(o: JSONObject): MemberRecord = MemberRecord(
            memberId = o.optString("memberId"),
            deviceName = o.optString("deviceName"),
            pubKeyB64 = o.optString("pubKeyB64"),
            version = o.optLong("version", 0L),
            removed = o.optBoolean("removed", false),
            editorId = o.optString("editorId"),
            editorPubB64 = o.optString("editorPubB64"),
            ts = o.optLong("ts", 0L),
            signature = o.optString("signature")
        )
    }
}

object WhitelistOps {
    fun nextVersion(local: Map<String, MemberRecord>, nowMs: Long = System.currentTimeMillis()): Long {
        val maxV = local.values.maxOfOrNull { it.version } ?: 0L
        return maxOf(nowMs, maxV + 1)
    }

    private fun beats(candidate: MemberRecord, local: MemberRecord): Boolean {
        if (candidate.version != local.version) return candidate.version > local.version
        if (candidate.removed != local.removed) return candidate.removed // tie-break remove wins
        return candidate.signature > local.signature // deterministic tie-break
    }

    /**
     * Pure merge with cryptographic checks. Remote entries removing selfMemberId are always ignored
     * (no remote phone can delete THIS phone from its own whitelist).
     */
    fun merge(
        local: Map<String, MemberRecord>,
        incoming: Collection<MemberRecord>,
        selfMemberId: String,
        maxClockDriftMs: Long = 15 * 60_000L
    ): Pair<Map<String, MemberRecord>, Int> {
        val out = HashMap(local)
        val activePubsBefore = HashMap<String, String>()
        local.values.filter { !it.removed }.forEach { activePubsBefore[it.memberId] = it.pubKeyB64 }

        val now = System.currentTimeMillis()
        var applied = 0
        // Apply removals/updates only after sorting by version ascending so latest state evaluated in order
        val sorted = incoming.sortedBy { it.version }
        for (entry in sorted) {
            if (entry.removed && entry.memberId == selfMemberId) continue // local self-protection
            if (!entry.isSignatureValid()) continue
            // Editor must be a currently active trusted member (either from local or earlier valid entry)
            val knownPub = out[entry.editorId]?.takeIf { !it.removed }?.pubKeyB64
            val editorPub = knownPub ?: activePubsBefore[entry.editorId]
            if (editorPub == null || editorPub != entry.editorPubB64) continue
            if (entry.ts > now + maxClockDriftMs) continue

            val existing = out[entry.memberId]
            if (existing == null) {
                if (entry.removed) continue // don't insert tombstones for strangers never seen
                out[entry.memberId] = entry
                applied++
            } else if (beats(entry, existing)) {
                out[entry.memberId] = entry
                applied++
            }
        }
        return Pair(out, applied)
    }

    fun activePublicKeys(wl: Map<String, MemberRecord>): Map<String, String> =
        wl.values.filter { !it.removed }.associate { it.memberId to it.pubKeyB64 }

    fun toJsonArray(wl: Map<String, MemberRecord>): JSONArray {
        val arr = JSONArray()
        wl.values.sortedBy { it.memberId }.forEach { arr.put(it.toJson()) }
        return arr
    }

    fun fromJsonArray(arr: JSONArray): Map<String, MemberRecord> {
        val m = LinkedHashMap<String, MemberRecord>()
        for (i in 0 until arr.length()) {
            val r = MemberRecord.fromJson(arr.optJSONObject(i) ?: continue)
            m[r.memberId] = r
        }
        return m
    }
}

class PasscodeGate(
    var saltB64: String,
    var hashB64: String,
    var failCount: Int = 0,
    var lockedUntilMs: Long = 0L
) {
    sealed class Result {
        object Success : Result()
        data class Wrong(val remainingUntilFreeze: Int) : Result()
        data class Frozen(val remainSeconds: Long) : Result()
    }

    fun updatePasscode(newPlain: String) {
        saltB64 = CryptoBox.newSaltB64()
        hashB64 = CryptoBox.pbkdf2Hash(newPlain, saltB64)
        failCount = 0
        lockedUntilMs = 0L
    }

    fun verify(plain: String, nowMs: Long = System.currentTimeMillis()): Result {
        if (nowMs < lockedUntilMs) return Result.Frozen((lockedUntilMs - nowMs + 999) / 1000L)
        val computed = CryptoBox.pbkdf2Hash(plain, saltB64)
        if (CryptoBox.constantTimeEquals(computed, hashB64)) {
            failCount = 0
            lockedUntilMs = 0L
            return Result.Success
        }
        failCount++
        val rem = 5 - (failCount % 5)
        if (failCount % 5 == 0) {
            val rounds = (failCount / 5) - 1
            val freezeSec = (60L shl rounds.coerceIn(0, 4)).coerceAtMost(1800L)
            lockedUntilMs = nowMs + freezeSec * 1000L
        }
        return Result.Wrong(if (rem == 5) 1 else rem)
    }
}

data class InvitePayload(
    val familyId: String,
    val familyName: String,
    val inviterId: String,
    val inviterName: String,
    val inviterPubB64: String,
    val inviterSeedForSign: String? = null, // never serialized
    val token: String,
    val expMs: Long,
    val urls: List<String>,
    val signature: String = ""
) {
    fun canonical(): String = Canon.pack(
        listOf("INV1", familyId, familyName, inviterId, inviterPubB64, token, expMs.toString(), Canon.pack(urls))
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("type", "family_invite_v1")
        put("familyId", familyId)
        put("familyName", familyName)
        put("inviterId", inviterId)
        put("inviterName", inviterName)
        put("inviterPubB64", inviterPubB64)
        put("token", token)
        put("expMs", expMs)
        put("urls", JSONArray(urls))
        put("signature", signature)
    }

    fun toCompactCode(): String {
        val b = toJson().toString().toByteArray(Charsets.UTF_8)
        return CryptoBox.b64(b)
    }

    companion object {
        fun create(
            familyId: String, familyName: String, inviterId: String, inviterName: String,
            inviterPubB64: String, inviterSeedB64: String, urls: List<String>, ttlMs: Long = 5 * 60_000L
        ): InvitePayload {
            val draft = InvitePayload(
                familyId, familyName, inviterId, inviterName, inviterPubB64, null,
                CryptoBox.randomToken(18), System.currentTimeMillis() + ttlMs, urls, ""
            )
            return draft.copy(signature = CryptoBox.signString(inviterSeedB64, draft.canonical()))
        }

        fun fromCompactCode(code: String): InvitePayload {
            val clean = code.trim()
            val jsonStr = if (clean.startsWith("{")) clean else String(CryptoBox.unb64(clean), Charsets.UTF_8)
            return fromJson(JSONObject(jsonStr))
        }

        fun fromJson(o: JSONObject): InvitePayload {
            val urls = ArrayList<String>()
            val arr = o.optJSONArray("urls") ?: JSONArray()
            for (i in 0 until arr.length()) urls.add(arr.optString(i))
            return InvitePayload(
                familyId = o.optString("familyId"),
                familyName = o.optString("familyName"),
                inviterId = o.optString("inviterId"),
                inviterName = o.optString("inviterName"),
                inviterPubB64 = o.optString("inviterPubB64"),
                token = o.optString("token"),
                expMs = o.optLong("expMs", 0L),
                urls = urls,
                signature = o.optString("signature")
            )
        }

        fun verify(inv: InvitePayload, nowMs: Long = System.currentTimeMillis()): Boolean =
            verifyReason(inv, nowMs) == null

        /**
         * Returns null when valid, else a clear user-facing Chinese reason.
         * Separates real expiry, clock skew and bad signature (previously all mislabeled as expired).
         * Tolerates +-3 minutes clock skew between two phones.
         */
        fun verifyReason(inv: InvitePayload, nowMs: Long = System.currentTimeMillis()): String? {
            val skewMs = 3 * 60_000L
            if (nowMs - skewMs > inv.expMs) {
                // 超出有效期 20 分钟以上大概率是本机时钟快了很多，提示调时间而非笼统说过期
                if (nowMs - inv.expMs > 15 * 60_000L) return "两台手机系统时间相差过大，请先把系统时间调准（本机时间偏快）"
                return "邀请码已过期（请让对方重新生成）"
            }
            if (inv.expMs - (nowMs - skewMs) > 25 * 60_000L) return "两台手机系统时间相差过大，请先把系统时间调准"
            if (inv.familyId.isBlank() || inv.inviterId.isBlank() || inv.inviterPubB64.isBlank()) return "邀请码信息不完整"
            if (!CryptoBox.verifyString(inv.inviterPubB64, inv.canonical(), inv.signature)) return "邀请码签名不匹配（请两台手机都更新到最新版后再试）"
            return null
        }
    }
}
