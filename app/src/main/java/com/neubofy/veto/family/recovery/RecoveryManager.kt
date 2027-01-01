package com.neubofy.veto.family.recovery

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.neubofy.veto.family.core.CommandEnvelope
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.core.PasscodeGate
import com.neubofy.veto.family.crypto.CryptoBox
import com.neubofy.veto.family.lock.LockController
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本机专用恢复密码管理器：凭据/会话存 DP 且同步 commit，收件箱存 CE。
 * 只通过注入的 [transport] 发包，不反向依赖引擎或网络客户端单例，便于 B2 双通道接线与无网络降级。
 */
class RecoveryManager private constructor(private val app: Context) {
    private val store = FamilyStore.get(app)
    private val lock = Any()

    @Volatile var transport: RecoveryTransport? = null
    @Volatile private var restoredOnce = false

    fun interface RecoveryTransport {
        fun sendTo(targetMemberId: String, action: String, params: Map<String, String>, ttlSec: Long): Boolean
    }

    private fun dp() = store.dpPrefs()
    private fun inboxPrefs() = app.getSharedPreferences(INBOX_PREFS_NAME, Context.MODE_PRIVATE)

    private fun readGate(): RecoveryPasswordGate {
        val p = dp()
        return RecoveryPasswordGate(
            saltB64 = p.getString(K_SALT, "") ?: "",
            hashB64 = p.getString(K_HASH, "") ?: "",
            iterations = p.getInt(K_ITER, 120_000),
            failCount = p.getInt(K_FAIL, 0),
            lockedUntilMs = p.getLong(K_UNTIL, 0L)
        )
    }

    private fun gateEditor(g: RecoveryPasswordGate) = dp().edit()
        .putString(K_SALT, g.saltB64)
        .putString(K_HASH, g.hashB64)
        .putInt(K_ITER, g.iterations)
        .putInt(K_FAIL, g.failCount)
        .putLong(K_UNTIL, g.lockedUntilMs)

    private fun outcomeToGate(o: GateOutcome) = RecoveryPasswordGate(o.saltB64, o.hashB64, o.iterations, o.failCount, o.lockedUntilMs)

    private fun readSessionLocked(): RecoverySession {
        val raw = dp().getString(K_SESSION, null) ?: return RecoverySession(state = RecoveryState.LOCKED)
        return try { RecoverySession.fromJson(JSONObject(raw)) } catch (_: Exception) { RecoverySession(state = RecoveryState.LOCKED) }
    }

    private fun commitSessionLocked(s: RecoverySession): Boolean =
        dp().edit().putString(K_SESSION, s.toJson().toString()).commit()

    private fun readInboxRawLocked(): List<RecoveryInboxItem> {
        val raw = inboxPrefs().getString(INBOX_KEY, null) ?: return emptyList()
        val arr = try { JSONArray(raw) } catch (_: Exception) { return emptyList() }
        val out = ArrayList<RecoveryInboxItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            try { out.add(RecoveryInboxItem.fromJson(o)) } catch (_: Exception) {}
        }
        return out
    }

    private fun inboxJson(items: List<RecoveryInboxItem>): String {
        val arr = JSONArray()
        for (it in items.take(RecoveryInboxRules.MAX_ITEMS)) arr.put(it.toJson())
        return arr.toString()
    }

    private fun readInboxCleanLocked(nowMs: Long): List<RecoveryInboxItem> {
        val raw = readInboxRawLocked()
        val clean = raw.filter { it.expiresAtMs > nowMs }.sortedByDescending { it.requestedAtMs }.take(RecoveryInboxRules.MAX_ITEMS)
        if (clean.size != raw.size) {
            inboxPrefs().edit().putString(INBOX_KEY, inboxJson(clean)).commit()
        }
        return clean
    }

    fun hasRecoveryPassword(): Boolean {
        val p = dp()
        return !(p.getString(K_SALT, "").isNullOrEmpty() || p.getString(K_HASH, "").isNullOrEmpty())
    }

    /** 返回空串表示成功，非空为中文错误文案。 */
    fun setRecoveryPassword(oldPlain: String?, newPlain: String): String {
        if (newPlain.length !in 8..64) return "恢复密码长度须为 8～64 位"
        synchronized(lock) {
            if (store.isLocked || !store.isUserUnlockedNow()) return "锁机中或尚未完成首次解锁，不能设置/修改恢复密码"
            val oldGate = readGate()
            if (oldGate.saltB64.isNotEmpty() && oldGate.hashB64.isNotEmpty()) {
                if (oldPlain.isNullOrEmpty()) return "修改恢复密码需先输入原恢复密码"
                val nowMs = System.currentTimeMillis()
                val out = oldGate.verify(oldPlain, nowMs)
                // 验证旧密码无论成败都先落盘失败/冻结计数，且在锁内与提交并发互斥
                if (!gateEditor(outcomeToGate(out)).commit()) return "恢复密码状态保存失败，请重试"
                if (!out.success) {
                    return when (val r = out.result) {
                        is PasscodeGate.Result.Frozen -> "恢复密码已冻结，请 ${r.remainSeconds} 秒后再试"
                        is PasscodeGate.Result.Wrong -> "原恢复密码错误（距离冻结还可尝试 ${r.remainingUntilFreeze} 次）"
                        else -> "原恢复密码错误"
                    }
                }
            }
            val created = try { RecoveryPasswordGate.create(newPlain) } catch (e: IllegalArgumentException) {
                return e.message ?: "恢复密码长度须为 8～64 位"
            }
            return if (gateEditor(created).commit()) "" else "保存恢复密码失败，请重试"
        }
    }

    /**
     * 同步方法，须由 UI/后台工作线程调用（120k PBKDF2 在调用线程、会话锁外执行）。
     * 始终返回给锁机页展示的中文状态/结果文案；成功提交申请或进入既有申请状态会写明等待家人批准。
     */
    fun submitRecoveryPassword(plain: String): String {
        if (!store.isLocked) return "本机当前未处于锁机状态"
        val gate = readGate()
        if (gate.saltB64.isEmpty() || gate.hashB64.isEmpty()) {
            return "本机未设置专用恢复密码，请联系其他家庭成员远程解锁"
        }
        val nowMs = System.currentTimeMillis()
        // 进入验证时已处冻结期的请求会被 verify 短路（未真正验哈希），合并时不得把短路当成输错累加
        val frozenAtEntry = nowMs < gate.lockedUntilMs
        // 锁外只拿密码比对结果；失败计数与冻结期必须在锁内基于最新 fresh gate 合并
        val snapshotOutcome = gate.verify(plain, nowMs)
        val committed: Boolean
        val finalOutcome: GateOutcome
        val effects: List<RecoveryEffect>
        val resultSession: RecoverySession
        val isRepeat = booleanArrayOf(false)
        synchronized(lock) {
            if (!store.isLocked) return "本机当前未处于锁机状态"
            val freshGate = readGate()
            if (freshGate.saltB64 != gate.saltB64 || freshGate.hashB64 != gate.hashB64) {
                return "恢复密码已在验证期间被修改，请重新输入"
            }
            val merged = RecoveryPasswordGate.mergeConcurrentOutcome(freshGate, snapshotOutcome.success, System.currentTimeMillis(), countFailure = !frozenAtEntry)
            finalOutcome = merged
            val cur = readSessionLocked()
            val editor = gateEditor(outcomeToGate(merged))
            if (merged.success) {
                val red = RecoveryReducer.onPasswordVerified(cur, nowMs, CryptoBox.randomToken(12))
                resultSession = red.session
                effects = red.effects
                isRepeat[0] = cur.state == RecoveryState.UNLOCK_REQUEST_PENDING && red.effects.none { it is RecoveryEffect.BroadcastRequest }
                editor.putString(K_SESSION, red.session.toJson().toString())
            } else {
                val red = RecoveryReducer.onPasswordFailed(cur, nowMs)
                resultSession = red.session
                effects = red.effects
                if (red.session != cur) editor.putString(K_SESSION, red.session.toJson().toString())
            }
            // 会话与门禁合并计数同一 SharedPreferences 一次原子 commit，成功后才执行外部 effects
            committed = editor.commit()
        }
        if (!committed) return "解锁申请保存失败，请稍后重试"
        if (!finalOutcome.success) {
            return when (val r = finalOutcome.result) {
                is PasscodeGate.Result.Frozen -> "输入错误次数过多，请 ${r.remainSeconds} 秒后重试"
                is PasscodeGate.Result.Wrong -> "恢复密码错误（剩余可尝试 ${r.remainingUntilFreeze} 次后触发冻结）"
                else -> "恢复密码验证未通过"
            }
        }
        for (e in effects) {
            if (e is RecoveryEffect.BroadcastRequest) fanOutRequest(resultSession)
        }
        if (isRepeat[0]) return "申请已提交，请等待家人批准（无需重复提交）"
        val otherCount = runCatching { store.activeMembers().keys.count { it != store.myMemberId() } }.getOrDefault(0)
        if (otherCount == 0) return "密码正确，但家庭内暂无其他成员可批准；可联系家人远程解锁"
        if (transport == null) return "恢复密码已验证（网络发送通道未就绪，申请已保存待补发），请等待家人批准"
        return "恢复密码已验证，解锁申请已发给家人，请等待任一其他成员批准"
    }

    fun cancelPendingRequest(): String {
        val effects: List<RecoveryEffect>
        val ok: Boolean
        synchronized(lock) {
            val red = RecoveryReducer.onCancel(readSessionLocked(), System.currentTimeMillis())
            ok = commitSessionLocked(red.session)
            effects = red.effects
        }
        if (!ok) return "取消申请保存失败，请重试"
        for (e in effects) {
            if (e is RecoveryEffect.BroadcastCancel) fanOutCancel(e.requestId)
        }
        return "已取消本次解锁申请"
    }

    fun currentSession(): RecoverySession = synchronized(lock) { readSessionLocked() }

    fun inboxItems(): List<RecoveryInboxItem> = synchronized(lock) { readInboxCleanLocked(System.currentTimeMillis()) }

    fun approveInbox(requestId: String, approve: Boolean): String {
        val decision = if (approve) "approve" else "reject"
        val targetId: String
        val requesterLabel: String
        val removedOk: Boolean
        synchronized(lock) {
            val items = readInboxCleanLocked(System.currentTimeMillis())
            val item = items.firstOrNull { it.requestId == requestId } ?: return "申请不存在或已过期"
            if (item.requesterId == store.myMemberId()) return "本机不能审批自己的解锁申请"
            if (item.requesterId !in runCatching { store.activeMembers().keys }.getOrDefault(emptySet())) {
                val left = items.filter { it.requestId != requestId }
                inboxPrefs().edit().putString(INBOX_KEY, inboxJson(left)).commit()
                return "对方已不在家庭成员白名单中，已移除该申请"
            }
            targetId = item.requesterId
            requesterLabel = item.requesterName.ifBlank { targetId }
            // 先移除本地卡持久化，随后尝试发送；发送失败返回明确未送达提示
            val left = items.filter { it.requestId != requestId }
            removedOk = inboxPrefs().edit().putString(INBOX_KEY, inboxJson(left)).commit()
        }
        if (!removedOk) return "本地审批状态保存失败，请重试"
        val sent = transport?.let { t ->
            runCatching {
                t.sendTo(targetId, if (approve) "recovery_unlock_approval" else "recovery_unlock_reject",
                    mapOf("requestId" to requestId, "decision" to decision), 300L)
            }.getOrDefault(false)
        } ?: false
        runCatching {
            store.audit(if (approve) "recovery_approve" else "recovery_reject",
                if (approve) "本机批准成员 $requesterLabel 的解锁申请" else "本机拒绝成员 $requesterLabel 的解锁申请",
                targetId, store.deviceName())
        }
        if (!sent) return "网络发送通道未就绪，批准/拒绝指令未发出（卡片已移除）"
        return ""
    }

    /** 锁机触发：重置本机申请会话为干净 LOCKED；收件箱是别人发给本机的申请，保留未过期卡。 */
    fun onLockEngaged() {
        synchronized(lock) {
            commitSessionLocked(RecoveryReducer.onLockEngaged(System.currentTimeMillis()).session)
        }
    }

    /**
     * 锁机/服务巡检调用：首次恢复走 restoreOnBoot（补执行崩溃前已 APPROVED 的解锁），其后走 onTick 处理过期与重播。
     * 申请过期只收敛会话为 LOCKED/EXPIRED，绝不改动 store.isLocked（设备锁机状态由锁机控制器决定）。
     */
    fun restoreAndTick() {
        val effects: List<RecoveryEffect>
        val resultSession: RecoverySession
        synchronized(lock) {
            val cur = readSessionLocked()
            if (!store.isLocked && cur.state == RecoveryState.LOCKED) {
                restoredOnce = true
                return
            }
            val nowMs = System.currentTimeMillis()
            val red = if (!restoredOnce) {
                restoredOnce = true
                RecoveryReducer.restoreOnBoot(cur, nowMs, store.isLocked)
            } else {
                RecoveryReducer.onTick(cur, nowMs)
            }
            if (red.session != cur || red.effects.any { it !is RecoveryEffect.PersistOnly }) {
                if (!commitSessionLocked(red.session)) return
            }
            resultSession = red.session
            effects = red.effects
        }
        for (e in effects) {
            when (e) {
                is RecoveryEffect.BroadcastRequest -> if (store.isLocked) fanOutRequest(resultSession)
                is RecoveryEffect.ExecuteUnlock -> {
                    if (store.isLocked) LockController.unlock(app, false)
                    synchronized(lock) {
                        val latest = readSessionLocked()
                        if (latest.state == RecoveryState.UNLOCK_REQUEST_APPROVED) {
                            commitSessionLocked(RecoveryReducer.onUnlockDone(latest, System.currentTimeMillis()).session)
                        }
                    }
                    runCatching { store.audit("unlock", "重启恢复执行已批准的家人解锁申请", e.approvalCmdId, store.deviceName()) }
                }
                else -> {}
            }
        }
    }

    fun handleRecoveryEnvelope(env: CommandEnvelope): Boolean {
        if (env.action !in RECOVERY_ACTIONS) return false
        val myId = store.myMemberId()
        // 本机自签与非白名单发送者一律由本模块拒收消费（返回 true），不让上层继续分发恶意 recovery 包
        if (env.senderId == myId) return true
        val activeIds = runCatching { store.activeMembers().keys }.getOrDefault(emptySet())
        if (env.senderId !in activeIds) return true
        val nowMs = System.currentTimeMillis()

        return when (env.action) {
            ACTION_REQUEST -> {
                if (env.params["requesterId"] != env.senderId) return false
                val requestId = env.params["requestId"] ?: return false
                if (requestId.isEmpty()) return false
                val item = RecoveryInboxItem(
                    requestId = requestId,
                    requesterId = env.senderId,
                    requesterName = env.params["requesterName"] ?: "",
                    reason = env.params["reason"] ?: "recovery_password",
                    requestedAtMs = env.params["requestedAtMs"]?.toLongOrNull() ?: env.ts,
                    expiresAtMs = env.params["expiresAtMs"]?.toLongOrNull() ?: (nowMs + RecoveryReducer.REQUEST_TTL_MS),
                    senderCmdId = env.cmdId
                )
                val isNew: Boolean
                val saved: Boolean
                synchronized(lock) {
                    val rawExisting = readInboxRawLocked()
                    val existing = rawExisting.filter { it.expiresAtMs > nowMs }
                    val (next, created) = RecoveryInboxRules.upsert(existing, item, env.senderId, activeIds, myId, nowMs)
                    isNew = created
                    saved = if (next != rawExisting) {
                        inboxPrefs().edit().putString(INBOX_KEY, inboxJson(next)).commit()
                    } else true
                }
                if (isNew && saved) postInboxNotification(item)
                true
            }
            ACTION_APPROVAL -> {
                if (env.params["decision"] == "reject") return false
                val requestId = env.params["requestId"] ?: return true
                val executed: Boolean
                synchronized(lock) {
                    val cur = readSessionLocked()
                    val red = RecoveryReducer.onApproval(cur, myId, activeIds, env.senderId, env.cmdId, requestId, nowMs)
                    if (red.session != cur || red.effects.any { it !is RecoveryEffect.PersistOnly }) {
                        if (!commitSessionLocked(red.session)) return false
                    }
                    executed = red.effects.any { it is RecoveryEffect.ExecuteUnlock }
                }
                if (executed) {
                    // 审批通过：先持久化 APPROVED，再执行幂等解锁，最后持久化 UNLOCK_EXECUTED
                    LockController.unlock(app, false)
                    synchronized(lock) {
                        val latest = readSessionLocked()
                        if (latest.state == RecoveryState.UNLOCK_REQUEST_APPROVED) {
                            commitSessionLocked(RecoveryReducer.onUnlockDone(latest, System.currentTimeMillis()).session)
                        }
                    }
                    runCatching { store.audit("unlock", "由家庭成员签名批准解锁", env.senderId, store.deviceName()) }
                }
                executed
            }
            ACTION_REJECT -> {
                val requestId = env.params["requestId"] ?: return true
                synchronized(lock) {
                    val cur = readSessionLocked()
                    val red = RecoveryReducer.onReject(cur, myId, activeIds, env.senderId, requestId, nowMs)
                    if (red.session != cur) commitSessionLocked(red.session)
                }
                true
            }
            ACTION_CANCEL -> {
                val requestId = env.params["requestId"] ?: return true
                synchronized(lock) {
                    val existing = readInboxRawLocked()
                    val next = RecoveryInboxRules.removeCancel(existing, env.senderId, requestId, nowMs)
                    if (next != existing) inboxPrefs().edit().putString(INBOX_KEY, inboxJson(next)).commit()
                }
                runCatching {
                    val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(requestId.hashCode())
                }
                true
            }
            else -> false
        }
    }

    /** 其他白名单成员直接发来的签名 unlock 信封：本机自签绝不接受。 */
    fun onRemoteMemberUnlock(env: CommandEnvelope) {
        val myId = runCatching { store.myMemberId() }.getOrDefault("")
        if (env.senderId == myId || env.senderId !in runCatching { store.activeMembers().keys }.getOrDefault(emptySet())) return
        if (store.isLocked) {
            LockController.unlock(app, false)
            runCatching { store.audit("unlock", "由家庭成员远程签名解锁", env.senderId, store.deviceName()) }
        }
        synchronized(lock) {
            commitSessionLocked(RecoveryReducer.onUnlockDone(readSessionLocked(), System.currentTimeMillis()).session)
        }
    }

    private fun fanOutRequest(session: RecoverySession) {
        val myId = store.myMemberId()
        val requesterName = store.activeMembers()[myId]?.deviceName?.takeIf { it.isNotBlank() } ?: store.deviceName()
        val params = mapOf(
            "requestId" to session.requestId,
            "requesterId" to myId,
            "requesterName" to requesterName,
            "requestedAtMs" to session.createdAtMs.toString(),
            "expiresAtMs" to session.expiresAtMs.toString(),
            "reason" to "recovery_password"
        )
        val targets = store.activeMembers().keys.filter { it != myId }
        val t = transport
        for (mid in targets) {
            t?.let { runCatching { it.sendTo(mid, ACTION_REQUEST, params, 600L) } }
        }
    }

    private fun fanOutCancel(requestId: String) {
        val myId = store.myMemberId()
        val params = mapOf("requestId" to requestId)
        val targets = store.activeMembers().keys.filter { it != myId }
        val t = transport
        for (mid in targets) {
            t?.let { runCatching { it.sendTo(mid, ACTION_CANCEL, params, 300L) } }
        }
    }

    private fun postInboxNotification(item: RecoveryInboxItem) {
        runCatching {
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_REQUESTS, "家人解锁审批请求", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val open = Intent(app, com.neubofy.veto.family.ui.FamilyActivity::class.java).apply {
                putExtra("open_recovery_inbox", true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pi = PendingIntent.getActivity(
                app, item.requestId.hashCode(), open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val who = item.requesterName.ifBlank { "家庭成员" }
            val n = NotificationCompat.Builder(app, CHANNEL_REQUESTS)
                .setSmallIcon(com.neubofy.veto.R.drawable.ic_notifications)
                .setContentTitle("家人申请远程解锁（待审批）")
                .setContentText("$who 提交了专用恢复密码解锁申请，点按前往审批")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(item.requestId.hashCode(), n)
        }
    }

    companion object {
        private const val K_SALT = "rec_salt"
        private const val K_HASH = "rec_hash"
        private const val K_ITER = "rec_iter"
        private const val K_FAIL = "rec_fail"
        private const val K_UNTIL = "rec_until"
        private const val K_SESSION = "recovery_session_v1"
        private const val INBOX_PREFS_NAME = "family_recovery_inbox"
        private const val INBOX_KEY = "recovery_inbox_v1"
        private const val CHANNEL_REQUESTS = "family_recovery_requests"

        const val ACTION_REQUEST = "recovery_unlock_request"
        const val ACTION_APPROVAL = "recovery_unlock_approval"
        const val ACTION_REJECT = "recovery_unlock_reject"
        const val ACTION_CANCEL = "recovery_unlock_cancel"
        private val RECOVERY_ACTIONS = setOf(ACTION_REQUEST, ACTION_APPROVAL, ACTION_REJECT, ACTION_CANCEL)

        @Volatile private var instance: RecoveryManager? = null
        fun get(ctx: Context): RecoveryManager =
            instance ?: synchronized(this) { instance ?: RecoveryManager(ctx.applicationContext).also { instance = it } }
    }
}
