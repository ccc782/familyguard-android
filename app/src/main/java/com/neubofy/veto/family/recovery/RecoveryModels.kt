package com.neubofy.veto.family.recovery

import com.neubofy.veto.family.core.PasscodeGate
import com.neubofy.veto.family.crypto.CryptoBox
import org.json.JSONArray
import org.json.JSONObject

enum class RecoveryState {
    LOCKED, RECOVERY_PASSWORD_VERIFIED, UNLOCK_REQUEST_PENDING,
    UNLOCK_REQUEST_APPROVED, UNLOCK_EXECUTED
}

data class RecoverySession(
    val state: RecoveryState,
    val requestId: String = "",
    val createdAtMs: Long = 0L,
    val expiresAtMs: Long = 0L,
    val approvedBy: String = "",
    val approvedCmdId: String = "",
    val approvedAtMs: Long = 0L,
    val rejections: List<String> = emptyList(),
    val lastBroadcastMs: Long = 0L,
    val lastOutcome: String = "NONE",
    val lastOutcomeAtMs: Long = 0L,
    val lastOutcomeBy: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("state", state.name)
        put("requestId", requestId)
        put("createdAtMs", createdAtMs)
        put("expiresAtMs", expiresAtMs)
        put("approvedBy", approvedBy)
        put("approvedCmdId", approvedCmdId)
        put("approvedAtMs", approvedAtMs)
        put("rejections", JSONArray(rejections))
        put("lastBroadcastMs", lastBroadcastMs)
        put("lastOutcome", lastOutcome)
        put("lastOutcomeAtMs", lastOutcomeAtMs)
        put("lastOutcomeBy", lastOutcomeBy)
    }

    companion object {
        fun fromJson(o: JSONObject): RecoverySession {
            val state = try {
                RecoveryState.valueOf(o.optString("state", RecoveryState.LOCKED.name))
            } catch (_: Exception) {
                RecoveryState.LOCKED
            }
            val rej = ArrayList<String>()
            val arr = o.optJSONArray("rejections")
            if (arr != null) for (i in 0 until arr.length()) rej.add(arr.optString(i))
            return RecoverySession(
                state = state,
                requestId = o.optString("requestId", ""),
                createdAtMs = o.optLong("createdAtMs", 0L),
                expiresAtMs = o.optLong("expiresAtMs", 0L),
                approvedBy = o.optString("approvedBy", ""),
                approvedCmdId = o.optString("approvedCmdId", ""),
                approvedAtMs = o.optLong("approvedAtMs", 0L),
                rejections = rej,
                lastBroadcastMs = o.optLong("lastBroadcastMs", 0L),
                lastOutcome = o.optString("lastOutcome", "NONE"),
                lastOutcomeAtMs = o.optLong("lastOutcomeAtMs", 0L),
                lastOutcomeBy = o.optString("lastOutcomeBy", "")
            )
        }
    }
}

sealed class RecoveryEffect {
    data class BroadcastRequest(val requestId: String) : RecoveryEffect()
    data class BroadcastCancel(val requestId: String) : RecoveryEffect()
    data class ExecuteUnlock(val approvalCmdId: String) : RecoveryEffect()
    object PersistOnly : RecoveryEffect()
}

data class ReduceResult(
    val session: RecoverySession,
    val effects: List<RecoveryEffect>,
    val trace: List<RecoveryState>
)

object RecoveryReducer {
    const val REQUEST_TTL_MS: Long = 600_000L
    const val RESEND_INTERVAL_MS: Long = 30_000L
    const val REQUEST_TTL: Long = REQUEST_TTL_MS
    const val RESEND_INTERVAL: Long = RESEND_INTERVAL_MS

    private fun expiredActive(s: RecoverySession, nowMs: Long): Boolean =
        (s.state == RecoveryState.UNLOCK_REQUEST_PENDING || s.state == RecoveryState.RECOVERY_PASSWORD_VERIFIED) &&
            nowMs >= s.expiresAtMs

    private fun cleanLocked(nowMs: Long, outcome: String): RecoverySession = RecoverySession(
        state = RecoveryState.LOCKED,
        lastOutcome = outcome,
        lastOutcomeAtMs = nowMs
    )

    fun onPasswordVerified(session: RecoverySession, nowMs: Long, newRequestId: String): ReduceResult {
        val trace = ArrayList<RecoveryState>()
        var base = session
        if (expiredActive(session, nowMs)) {
            base = cleanLocked(nowMs, "EXPIRED")
            trace.add(RecoveryState.LOCKED)
        } else {
            trace.add(session.state)
        }

        if (base.state == RecoveryState.UNLOCK_REQUEST_PENDING && nowMs < base.expiresAtMs) {
            if (nowMs - base.lastBroadcastMs < RESEND_INTERVAL_MS) {
                // 30s 节流：不换 requestId、不延时有效期、不重复广播
                return ReduceResult(base, emptyList(), trace)
            }
            trace.add(RecoveryState.UNLOCK_REQUEST_PENDING)
            val updated = base.copy(lastBroadcastMs = nowMs)
            return ReduceResult(updated, listOf(RecoveryEffect.BroadcastRequest(base.requestId)), trace)
        }

        // 本机输入密码正确只提交申请，绝不直接解锁；本机自批结构性禁止
        val verified = base.copy(
            state = RecoveryState.RECOVERY_PASSWORD_VERIFIED,
            requestId = newRequestId,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + REQUEST_TTL_MS,
            approvedBy = "",
            approvedCmdId = "",
            approvedAtMs = 0L,
            rejections = emptyList(),
            lastBroadcastMs = nowMs,
            lastOutcome = "REQUEST_PENDING",
            lastOutcomeAtMs = nowMs
        )
        trace.add(RecoveryState.RECOVERY_PASSWORD_VERIFIED)
        val pending = verified.copy(state = RecoveryState.UNLOCK_REQUEST_PENDING)
        trace.add(RecoveryState.UNLOCK_REQUEST_PENDING)
        return ReduceResult(pending, listOf(RecoveryEffect.BroadcastRequest(newRequestId)), trace)
    }

    fun onPasswordFailed(session: RecoverySession, nowMs: Long): ReduceResult {
        if (expiredActive(session, nowMs)) {
            return ReduceResult(cleanLocked(nowMs, "EXPIRED"), listOf(RecoveryEffect.PersistOnly), listOf(session.state, RecoveryState.LOCKED))
        }
        return ReduceResult(session, emptyList(), listOf(session.state))
    }

    // PersistOnly 仅为持久化提示标记，此处直接返回 ExecuteUnlock 表示必须执行解锁
    fun onApproval(
        session: RecoverySession,
        selfMemberId: String,
        activeMemberIds: Set<String>,
        approverId: String,
        approverCmdId: String,
        requestId: String,
        nowMs: Long
    ): ReduceResult {
        val allowed = approverId != selfMemberId &&
            approverId in activeMemberIds &&
            session.state == RecoveryState.UNLOCK_REQUEST_PENDING &&
            requestId.isNotEmpty() && requestId == session.requestId &&
            nowMs < session.expiresAtMs
        if (!allowed) {
            if (expiredActive(session, nowMs)) return onTick(session, nowMs)
            return ReduceResult(session, emptyList(), listOf(session.state))
        }
        val approved = session.copy(
            state = RecoveryState.UNLOCK_REQUEST_APPROVED,
            approvedBy = approverId,
            approvedCmdId = approverCmdId,
            approvedAtMs = nowMs,
            lastOutcome = "APPROVED",
            lastOutcomeAtMs = nowMs,
            lastOutcomeBy = approverId
        )
        return ReduceResult(approved, listOf(RecoveryEffect.ExecuteUnlock(approverCmdId)), listOf(session.state, RecoveryState.UNLOCK_REQUEST_APPROVED))
    }

    fun onReject(
        session: RecoverySession,
        selfMemberId: String,
        activeMemberIds: Set<String>,
        rejectorId: String,
        requestId: String,
        nowMs: Long
    ): ReduceResult {
        val allowed = rejectorId != selfMemberId &&
            rejectorId in activeMemberIds &&
            session.state == RecoveryState.UNLOCK_REQUEST_PENDING &&
            requestId.isNotEmpty() && requestId == session.requestId &&
            nowMs < session.expiresAtMs
        if (!allowed) return ReduceResult(session, emptyList(), listOf(session.state))
        val rej = if (rejectorId in session.rejections) session.rejections else session.rejections + rejectorId
        return ReduceResult(session.copy(rejections = rej), listOf(RecoveryEffect.PersistOnly), listOf(session.state))
    }

    fun onCancel(session: RecoverySession, nowMs: Long): ReduceResult {
        val oldRequestId = session.requestId
        val locked = cleanLocked(nowMs, "CANCELLED")
        val effects = if (oldRequestId.isNotEmpty()) listOf(RecoveryEffect.BroadcastCancel(oldRequestId)) else emptyList()
        val trace = if (session.state != RecoveryState.LOCKED) listOf(session.state, RecoveryState.LOCKED) else listOf(RecoveryState.LOCKED)
        return ReduceResult(locked, effects, trace)
    }

    fun onTick(session: RecoverySession, nowMs: Long): ReduceResult {
        if (expiredActive(session, nowMs)) {
            return ReduceResult(cleanLocked(nowMs, "EXPIRED"), emptyList(), listOf(session.state, RecoveryState.LOCKED))
        }
        if (session.state == RecoveryState.UNLOCK_REQUEST_PENDING &&
            session.requestId.isNotEmpty() &&
            nowMs - session.lastBroadcastMs >= RESEND_INTERVAL_MS
        ) {
            val updated = session.copy(lastBroadcastMs = nowMs)
            return ReduceResult(updated, listOf(RecoveryEffect.BroadcastRequest(session.requestId)), listOf(session.state))
        }
        return ReduceResult(session, emptyList(), listOf(session.state))
    }

    fun onLockEngaged(nowMs: Long): ReduceResult =
        ReduceResult(cleanLocked(nowMs, "LOCKED"), listOf(RecoveryEffect.PersistOnly), listOf(RecoveryState.LOCKED))

    fun onUnlockDone(session: RecoverySession, nowMs: Long): ReduceResult {
        val done = session.copy(
            state = RecoveryState.UNLOCK_EXECUTED,
            requestId = "",
            expiresAtMs = 0L,
            lastOutcome = "UNLOCK_DONE",
            lastOutcomeAtMs = nowMs
        )
        return ReduceResult(done, listOf(RecoveryEffect.PersistOnly), listOf(session.state, RecoveryState.UNLOCK_EXECUTED))
    }

    fun restoreOnBoot(session: RecoverySession, nowMs: Long, isDeviceLocked: Boolean): ReduceResult {
        if (session.state == RecoveryState.UNLOCK_REQUEST_APPROVED) {
            return if (isDeviceLocked) {
                ReduceResult(session, listOf(RecoveryEffect.ExecuteUnlock(session.approvedCmdId)), listOf(session.state))
            } else {
                val done = session.copy(state = RecoveryState.UNLOCK_EXECUTED, requestId = "", expiresAtMs = 0L, lastOutcome = "UNLOCK_DONE", lastOutcomeAtMs = nowMs)
                ReduceResult(done, emptyList(), listOf(session.state, RecoveryState.UNLOCK_EXECUTED))
            }
        }
        if (session.state == RecoveryState.UNLOCK_REQUEST_PENDING || session.state == RecoveryState.RECOVERY_PASSWORD_VERIFIED) {
            if (nowMs >= session.expiresAtMs) {
                return ReduceResult(cleanLocked(nowMs, "EXPIRED"), emptyList(), listOf(session.state, RecoveryState.LOCKED))
            }
            val converged = session.copy(state = RecoveryState.UNLOCK_REQUEST_PENDING)
            return onTick(converged, nowMs)
        }
        return ReduceResult(session, emptyList(), listOf(session.state))
    }
}

data class GateOutcome(
    val saltB64: String,
    val hashB64: String,
    val iterations: Int,
    val failCount: Int,
    val lockedUntilMs: Long,
    val result: PasscodeGate.Result,
    val success: Boolean
)

/** 本机专用恢复密码门禁：salt/hash 仅存本机 DP，永不同步、永不出机。 */
class RecoveryPasswordGate(
    val saltB64: String,
    val hashB64: String,
    val iterations: Int = 120_000,
    val failCount: Int = 0,
    val lockedUntilMs: Long = 0L
) {
    companion object {
        fun create(plain: String): RecoveryPasswordGate {
            if (plain.length !in 8..64) throw IllegalArgumentException("恢复密码长度须为 8～64 位")
            val salt = CryptoBox.newSaltB64()
            val hash = CryptoBox.pbkdf2Hash(plain, salt, 120_000)
            return RecoveryPasswordGate(salt, hash, 120_000, 0, 0L)
        }

        private fun freezeSecondsFor(failCount: Int): Long =
            minOf(1800L, 60L * (1L shl minOf((failCount / 5) - 1, 20)))

        /**
         * 并发合并：把锁外已完成 PBKDF2 比对的结果合并进锁内最新重读的 [fresh]。
         * 每个已验证失败的提交都必须累加 failCount 防并发丢计数；lockedUntilMs 取 maxOf 绝不把更长的冻结期缩短。
         */
        fun mergeConcurrentOutcome(fresh: RecoveryPasswordGate, success: Boolean, nowMs: Long, countFailure: Boolean = true): GateOutcome {
            if (success) {
                if (nowMs < fresh.lockedUntilMs) {
                    val remainSec = (fresh.lockedUntilMs - nowMs + 999L) / 1000L
                    return GateOutcome(fresh.saltB64, fresh.hashB64, fresh.iterations, fresh.failCount, fresh.lockedUntilMs, PasscodeGate.Result.Frozen(remainSec), false)
                }
                return GateOutcome(fresh.saltB64, fresh.hashB64, fresh.iterations, 0, 0L, PasscodeGate.Result.Success, true)
            }
            // 冻结开始后新进来的请求根本没跑 PBKDF2（success=false 只是短路返回），不计失败；冻结前已在途的哈希必须补计
            if (!countFailure && nowMs < fresh.lockedUntilMs) {
                val remainSec = (fresh.lockedUntilMs - nowMs + 999L) / 1000L
                return GateOutcome(fresh.saltB64, fresh.hashB64, fresh.iterations, fresh.failCount, fresh.lockedUntilMs, PasscodeGate.Result.Frozen(remainSec), false)
            }
            val nextFail = fresh.failCount + 1
            val computedUntil = if (nextFail % 5 == 0) nowMs + freezeSecondsFor(nextFail) * 1000L else 0L
            val mergedUntil = maxOf(fresh.lockedUntilMs, computedUntil)
            return if (mergedUntil > nowMs) {
                val remainSec = (mergedUntil - nowMs + 999L) / 1000L
                GateOutcome(fresh.saltB64, fresh.hashB64, fresh.iterations, nextFail, mergedUntil, PasscodeGate.Result.Frozen(remainSec), false)
            } else {
                GateOutcome(fresh.saltB64, fresh.hashB64, fresh.iterations, nextFail, 0L, PasscodeGate.Result.Wrong(5 - nextFail % 5), false)
            }
        }
    }

    fun mergeConcurrentOutcome(success: Boolean, nowMs: Long, countFailure: Boolean = true): GateOutcome =
        mergeConcurrentOutcome(this, success, nowMs, countFailure)

    fun verify(plain: String, nowMs: Long): GateOutcome {
        if (nowMs < lockedUntilMs) {
            val remainSec = (lockedUntilMs - nowMs + 999L) / 1000L
            return GateOutcome(saltB64, hashB64, iterations, failCount, lockedUntilMs, PasscodeGate.Result.Frozen(remainSec), false)
        }
        val lengthOk = plain.length in 8..64
        val matched = if (lengthOk) {
            val computed = CryptoBox.pbkdf2Hash(plain, saltB64, iterations)
            CryptoBox.constantTimeEquals(computed, hashB64)
        } else false
        if (matched) {
            return GateOutcome(saltB64, hashB64, iterations, 0, 0L, PasscodeGate.Result.Success, true)
        }
        return mergeConcurrentOutcome(this, false, nowMs)
    }
}

data class RecoveryInboxItem(
    val requestId: String,
    val requesterId: String,
    val requesterName: String,
    val reason: String = "recovery_password",
    val requestedAtMs: Long,
    val expiresAtMs: Long,
    val senderCmdId: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("requestId", requestId)
        put("requesterId", requesterId)
        put("requesterName", requesterName)
        put("reason", reason)
        put("requestedAtMs", requestedAtMs)
        put("expiresAtMs", expiresAtMs)
        put("senderCmdId", senderCmdId)
    }

    companion object {
        fun fromJson(o: JSONObject): RecoveryInboxItem = RecoveryInboxItem(
            requestId = o.optString("requestId", ""),
            requesterId = o.optString("requesterId", ""),
            requesterName = o.optString("requesterName", ""),
            reason = o.optString("reason", "recovery_password"),
            requestedAtMs = o.optLong("requestedAtMs", 0L),
            expiresAtMs = o.optLong("expiresAtMs", 0L),
            senderCmdId = o.optString("senderCmdId", "")
        )
    }
}

object RecoveryInboxRules {
    const val MAX_ITEMS: Int = 50

    fun upsert(
        existing: List<RecoveryInboxItem>,
        item: RecoveryInboxItem,
        senderId: String,
        activeMemberIds: Set<String>,
        selfMemberId: String,
        nowMs: Long
    ): Pair<List<RecoveryInboxItem>, Boolean> {
        val cleaned = existing.filter { it.expiresAtMs > nowMs }
        val valid = senderId == item.requesterId &&
            item.requesterId in activeMemberIds &&
            item.requesterId != selfMemberId &&
            item.requestId.isNotEmpty() &&
            item.expiresAtMs > nowMs
        if (!valid || cleaned.any { it.requestId == item.requestId }) {
            return Pair(capList(cleaned), false)
        }
        return Pair(capList(listOf(item) + cleaned), true)
    }

    fun removeCancel(existing: List<RecoveryInboxItem>, requesterId: String, requestId: String, nowMs: Long): List<RecoveryInboxItem> =
        existing.filterNot { it.requesterId == requesterId && it.requestId == requestId }
            .filter { it.expiresAtMs > nowMs }

    private fun capList(list: List<RecoveryInboxItem>): List<RecoveryInboxItem> =
        list.sortedByDescending { it.requestedAtMs }.take(MAX_ITEMS)
}
