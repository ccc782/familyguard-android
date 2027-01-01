package com.neubofy.veto.family.recovery

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecoveryReducerTest {
    private val selfId = "SELF"
    private val activeIds = setOf("SELF", "P1", "P2", "P3")
    private val t0 = 1_700_000_000_000L

    private fun pendingSession(): RecoverySession =
        RecoveryReducer.onPasswordVerified(RecoverySession(RecoveryState.LOCKED), t0, "req_AAA111").session

    @Test
    fun constants_and_session_json_roundtrip() {
        assertEquals(600_000L, RecoveryReducer.REQUEST_TTL_MS)
        assertEquals(30_000L, RecoveryReducer.RESEND_INTERVAL_MS)
        val orig = RecoverySession(
            state = RecoveryState.UNLOCK_REQUEST_APPROVED,
            requestId = "req_123",
            createdAtMs = 100L,
            expiresAtMs = 700_100L,
            approvedBy = "P1",
            approvedCmdId = "cmd_123456",
            approvedAtMs = 200L,
            rejections = listOf("P2", "P3"),
            lastBroadcastMs = 150L,
            lastOutcome = "APPROVED",
            lastOutcomeAtMs = 200L,
            lastOutcomeBy = "P1"
        )
        val restored = RecoverySession.fromJson(JSONObject(orig.toJson().toString()))
        assertEquals(orig, restored)
        assertEquals(RecoveryState.LOCKED, RecoverySession.fromJson(JSONObject("{\"state\":\"BAD\"}")).state)
    }

    @Test
    fun passwordVerified_createsPendingAndThrottles30s() {
        val r = RecoveryReducer.onPasswordVerified(RecoverySession(RecoveryState.LOCKED), t0, "req_NEW123")
        assertEquals(RecoveryState.UNLOCK_REQUEST_PENDING, r.session.state)
        assertEquals("req_NEW123", r.session.requestId)
        assertEquals(t0, r.session.createdAtMs)
        assertEquals(t0 + 600_000L, r.session.expiresAtMs)
        assertEquals(t0, r.session.lastBroadcastMs)
        assertEquals(
            listOf(RecoveryState.LOCKED, RecoveryState.RECOVERY_PASSWORD_VERIFIED, RecoveryState.UNLOCK_REQUEST_PENDING),
            r.trace
        )
        assertTrue(r.effects.contains(RecoveryEffect.BroadcastRequest("req_NEW123")))
        assertFalse(r.effects.any { it is RecoveryEffect.ExecuteUnlock })

        val within = RecoveryReducer.onPasswordVerified(r.session, t0 + 29_999L, "req_DIFFERENT")
        assertEquals("req_NEW123", within.session.requestId)
        assertEquals(t0 + 600_000L, within.session.expiresAtMs)
        assertEquals(t0, within.session.lastBroadcastMs)
        assertFalse(within.effects.any { it is RecoveryEffect.BroadcastRequest })

        val after30 = RecoveryReducer.onPasswordVerified(r.session, t0 + 30_000L, "req_DIFFERENT2")
        assertEquals("req_NEW123", after30.session.requestId)
        assertEquals(t0 + 600_000L, after30.session.expiresAtMs)
        assertEquals(t0 + 30_000L, after30.session.lastBroadcastMs)
        assertEquals(listOf(RecoveryEffect.BroadcastRequest("req_NEW123")), after30.effects.filterIsInstance<RecoveryEffect.BroadcastRequest>())
        assertTrue(after30.trace.contains(RecoveryState.UNLOCK_REQUEST_PENDING))
    }

    @Test
    fun tick_expiry_and_reverifyAfterExpiry() {
        val p = pendingSession()
        val tickNo = RecoveryReducer.onTick(p, t0 + 29_999L)
        assertFalse(tickNo.effects.any { it is RecoveryEffect.BroadcastRequest })
        val tickYes = RecoveryReducer.onTick(p, t0 + 30_000L)
        assertTrue(tickYes.effects.contains(RecoveryEffect.BroadcastRequest(p.requestId)))
        assertEquals(p.expiresAtMs, tickYes.session.expiresAtMs)

        val atBoundary = RecoveryReducer.onTick(p, p.expiresAtMs)
        assertEquals(RecoveryState.LOCKED, atBoundary.session.state)
        assertEquals("EXPIRED", atBoundary.session.lastOutcome)
        assertEquals("", atBoundary.session.requestId)
        assertEquals(0L, atBoundary.session.expiresAtMs)
        assertFalse(atBoundary.effects.any { it is RecoveryEffect.ExecuteUnlock })

        // 过期后再输对密码：trace 先过 LOCKED 再到新 PENDING，并生成全新 requestId
        val re = RecoveryReducer.onPasswordVerified(p, p.expiresAtMs, "req_FRESH99")
        assertEquals(RecoveryState.UNLOCK_REQUEST_PENDING, re.session.state)
        assertEquals("req_FRESH99", re.session.requestId)
        assertEquals(p.expiresAtMs + 600_000L, re.session.expiresAtMs)
        assertEquals(listOf(RecoveryState.LOCKED, RecoveryState.RECOVERY_PASSWORD_VERIFIED, RecoveryState.UNLOCK_REQUEST_PENDING), re.trace)
        assertFalse(re.effects.any { it is RecoveryEffect.ExecuteUnlock })

        val failSame = RecoveryReducer.onPasswordFailed(p, t0 + 1000L)
        assertEquals(p, failSame.session)
        assertTrue(failSame.effects.isEmpty())
        val failExpired = RecoveryReducer.onPasswordFailed(p, p.expiresAtMs + 1L)
        assertEquals(RecoveryState.LOCKED, failExpired.session.state)
        assertEquals("EXPIRED", failExpired.session.lastOutcome)
    }

    @Test
    fun approvalHardGuards_andConcurrentUnlockDone() {
        val p = pendingSession()
        val ok = RecoveryReducer.onApproval(p, selfId, activeIds, "P1", "cmd_OK123456", p.requestId, t0 + 1000L)
        assertEquals(RecoveryState.UNLOCK_REQUEST_APPROVED, ok.session.state)
        assertEquals("P1", ok.session.approvedBy)
        assertEquals("cmd_OK123456", ok.session.approvedCmdId)
        assertEquals("APPROVED", ok.session.lastOutcome)
        assertTrue(ok.effects.contains(RecoveryEffect.ExecuteUnlock("cmd_OK123456")))

        // 并发第二次批准：已非 PENDING，忽略且无 ExecuteUnlock
        val dupAfterApproved = RecoveryReducer.onApproval(ok.session, selfId, activeIds, "P2", "cmd_P2_9999", p.requestId, t0 + 2000L)
        assertFalse(dupAfterApproved.effects.any { it is RecoveryEffect.ExecuteUnlock })
        assertEquals(ok.session, dupAfterApproved.session)

        // 自批结构性禁止
        val selfAp = RecoveryReducer.onApproval(p, selfId, activeIds, selfId, "cmd_SELF123", p.requestId, t0 + 1000L)
        assertEquals(p, selfAp.session)
        assertTrue(selfAp.effects.isEmpty())

        // 非白名单成员 / 错 requestId / 空 requestId 拒绝
        for (ap in listOf("STRANGER", selfId)) {
            assertTrue(RecoveryReducer.onApproval(p, selfId, activeIds, ap, "cmd_x123456", p.requestId, t0 + 1000L).effects.isEmpty())
        }
        assertTrue(RecoveryReducer.onApproval(p, selfId, activeIds, "P1", "cmd_x123456", "wrong_id", t0 + 1000L).effects.isEmpty())
        assertTrue(RecoveryReducer.onApproval(p, selfId, activeIds, "P1", "cmd_x123456", "", t0 + 1000L).effects.isEmpty())

        // 恰好到期 nowMs == expiresAtMs 视为过期，绝不解锁
        val atExp = RecoveryReducer.onApproval(p, selfId, activeIds, "P1", "cmd_x123456", p.requestId, p.expiresAtMs)
        assertFalse(atExp.effects.any { it is RecoveryEffect.ExecuteUnlock })
        assertEquals(RecoveryState.LOCKED, atExp.session.state)

        // 非 PENDING 会话忽略审批
        val fromLocked = RecoveryReducer.onApproval(RecoverySession(RecoveryState.LOCKED), selfId, activeIds, "P1", "cmd_x123456", p.requestId, t0 + 1000L)
        assertEquals(RecoveryState.LOCKED, fromLocked.session.state)
        assertTrue(fromLocked.effects.isEmpty())

        val done = RecoveryReducer.onUnlockDone(ok.session, t0 + 3000L)
        assertEquals(RecoveryState.UNLOCK_EXECUTED, done.session.state)
        assertEquals("UNLOCK_DONE", done.session.lastOutcome)
        assertEquals("", done.session.requestId)
        assertEquals(0L, done.session.expiresAtMs)
    }

    @Test
    fun reject_cancel_and_lockEngaged() {
        val p = pendingSession()
        val rej = RecoveryReducer.onReject(p, selfId, activeIds, "P1", p.requestId, t0 + 1000L)
        assertEquals(RecoveryState.UNLOCK_REQUEST_PENDING, rej.session.state)
        assertEquals(listOf("P1"), rej.session.rejections)
        assertEquals(p.expiresAtMs, rej.session.expiresAtMs)
        assertFalse(rej.effects.any { it is RecoveryEffect.ExecuteUnlock })

        // 拒绝不阻止其他白名单成员后续批准
        val apAfterRej = RecoveryReducer.onApproval(rej.session, selfId, activeIds, "P2", "cmd_P2_ok99", p.requestId, t0 + 2000L)
        assertEquals(RecoveryState.UNLOCK_REQUEST_APPROVED, apAfterRej.session.state)
        assertTrue(apAfterRej.effects.contains(RecoveryEffect.ExecuteUnlock("cmd_P2_ok99")))

        assertTrue(RecoveryReducer.onReject(p, selfId, activeIds, selfId, p.requestId, t0 + 1000L).session.rejections.isEmpty())
        assertTrue(RecoveryReducer.onReject(p, selfId, activeIds, "OUTSIDER", p.requestId, t0 + 1000L).session.rejections.isEmpty())
        assertTrue(RecoveryReducer.onReject(p, selfId, activeIds, "P1", "other_req", t0 + 1000L).session.rejections.isEmpty())

        val c = RecoveryReducer.onCancel(p, t0 + 5000L)
        assertEquals(RecoveryState.LOCKED, c.session.state)
        assertEquals("CANCELLED", c.session.lastOutcome)
        assertEquals(t0 + 5000L, c.session.lastOutcomeAtMs)
        assertEquals("", c.session.requestId)
        assertEquals(0L, c.session.expiresAtMs)
        assertTrue(c.effects.contains(RecoveryEffect.BroadcastCancel(p.requestId)))

        val cClean = RecoveryReducer.onCancel(RecoverySession(RecoveryState.LOCKED), t0 + 6000L)
        assertFalse(cClean.effects.any { it is RecoveryEffect.BroadcastCancel })

        val dirtyApproved = apAfterRej.session
        val le = RecoveryReducer.onLockEngaged(t0 + 7000L)
        assertEquals(RecoveryState.LOCKED, le.session.state)
        assertEquals("", le.session.requestId)
        assertEquals("", le.session.approvedBy)
        assertEquals(emptyList<String>(), le.session.rejections)
        assertTrue(le.trace.contains(RecoveryState.LOCKED))
        assertFalse(dirtyApproved.requestId.isEmpty())
    }

    @Test
    fun restoreOnBoot_rules() {
        val approved = RecoveryReducer.onApproval(pendingSession(), selfId, activeIds, "P1", "cmd_REBOOT1", "req_AAA111", t0 + 1000L).session
        val stillLocked = RecoveryReducer.restoreOnBoot(approved, t0 + 2000L, true)
        assertEquals(RecoveryState.UNLOCK_REQUEST_APPROVED, stillLocked.session.state)
        assertTrue(stillLocked.effects.contains(RecoveryEffect.ExecuteUnlock("cmd_REBOOT1")))

        val alreadyUnlocked = RecoveryReducer.restoreOnBoot(approved, t0 + 2000L, false)
        assertEquals(RecoveryState.UNLOCK_EXECUTED, alreadyUnlocked.session.state)
        assertFalse(alreadyUnlocked.effects.any { it is RecoveryEffect.ExecuteUnlock })

        val pExpired = RecoveryReducer.restoreOnBoot(pendingSession(), t0 + 600_000L, true)
        assertEquals(RecoveryState.LOCKED, pExpired.session.state)
        assertEquals("EXPIRED", pExpired.session.lastOutcome)

        val pKeep = RecoveryReducer.restoreOnBoot(pendingSession(), t0 + 10_000L, true)
        assertEquals(RecoveryState.UNLOCK_REQUEST_PENDING, pKeep.session.state)
        assertEquals("req_AAA111", pKeep.session.requestId)
    }

    private fun inboxItem(rid: String, reqId: String = "P1", exp: Long = t0 + 600_000L, reqAt: Long = t0, cmd: String = "cmd1") =
        RecoveryInboxItem(rid, reqId, "申请者手机", "recovery_password", reqAt, exp, cmd)

    @Test
    fun inboxRules_dedup_whitelist_self_and_expiry() {
        val item = inboxItem("R1")
        val round = RecoveryInboxItem.fromJson(JSONObject(item.toJson().toString()))
        assertEquals(item, round)

        val (l1, isNew1) = RecoveryInboxRules.upsert(emptyList(), item, "P1", activeIds, selfId, t0)
        assertTrue(isNew1)
        assertEquals(1, l1.size)

        // 相同 requestId 不同 senderCmdId 重发去重不重复建卡
        val (l2, isNew2) = RecoveryInboxRules.upsert(l1, item.copy(senderCmdId = "cmd_other"), "P1", activeIds, selfId, t0 + 10)
        assertFalse(isNew2)
        assertEquals(1, l2.size)

        // senderId 与 requesterId 不符 / 非白名单 / 本机自申请 / 已过期 均拒绝
        val badSender = RecoveryInboxRules.upsert(emptyList(), item.copy(requestId = "R2"), "P2", activeIds, selfId, t0)
        assertFalse(badSender.second)
        assertTrue(badSender.first.isEmpty())
        val notWl = RecoveryInboxRules.upsert(emptyList(), inboxItem("R3", "STRANGER"), "STRANGER", activeIds, selfId, t0)
        assertFalse(notWl.second)
        val selfReq = RecoveryInboxRules.upsert(emptyList(), inboxItem("R4", selfId), selfId, activeIds, selfId, t0)
        assertFalse(selfReq.second)
        val expiredItem = RecoveryInboxRules.upsert(emptyList(), inboxItem("R5", "P2", exp = t0), "P2", activeIds, selfId, t0)
        assertFalse(expiredItem.second)

        // 过期清理与 50 条上限（保留最新）
        val many = (1..60).map { inboxItem("ID_$it", "P2", t0 + 600_000L, t0 + it) }
        var cur = emptyList<RecoveryInboxItem>()
        for (m in many) cur = RecoveryInboxRules.upsert(cur, m, "P2", activeIds, selfId, t0 + 1).first
        assertEquals(50, cur.size)
        assertFalse(cur.any { it.requestId == "ID_1" })
        assertTrue(cur.any { it.requestId == "ID_60" })

        val withOld = listOf(inboxItem("OLD", "P1", exp = t0 - 1L)) + cur
        val cleaned = RecoveryInboxRules.upsert(withOld, inboxItem("NEW_OK", "P1"), "P1", activeIds, selfId, t0)
        assertFalse(cleaned.first.any { it.requestId == "OLD" })
    }

    @Test
    fun inboxRemoveCancel_preciseMatchAndExpiryCleanup() {
        val a = inboxItem("R_SAME", "P1", t0 + 100_000L, t0)
        val b = inboxItem("R_SAME", "P2", t0 + 100_000L, t0)
        val c = inboxItem("R_OTHER", "P1", t0 + 100_000L, t0)
        val expired = inboxItem("R_OLD", "P1", t0, t0)
        val out = RecoveryInboxRules.removeCancel(listOf(a, b, c, expired), "P1", "R_SAME", t0 + 1000L)
        assertEquals(2, out.size)
        assertTrue(out.any { it.requesterId == "P2" && it.requestId == "R_SAME" })
        assertTrue(out.any { it.requestId == "R_OTHER" })
        assertFalse(out.any { it.requestId == "R_OLD" })
    }
}
