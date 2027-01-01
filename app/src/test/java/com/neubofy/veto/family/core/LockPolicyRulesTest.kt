package com.neubofy.veto.family.core

import com.neubofy.veto.family.crypto.CryptoBox
import org.junit.Assert.*
import org.junit.Test

class LockPolicyRulesTest {
    private val kA = CryptoBox.generateEd25519()
    private val active = mapOf("A" to kA.pubB64)
    private val now = 1_700_000_000_000L

    private fun signed(
        cmdId: String = CryptoBox.randomToken(12),
        nonce: String = CryptoBox.randomToken(12),
        ttlSec: Long = 60L
    ): CommandEnvelope = CommandEnvelope.createSigned(
        kA.seedB64, "FAM", "A", "B", "lock", mapOf("x" to "1"),
        ttlSec = ttlSec, nowMs = now, nonce = nonce
    ).let { draft ->
        // createSigned 内部随机生成 cmdId，边界用例需用指定 cmdId 重签
        if (cmdId != draft.cmdId) {
            val copy = draft.copy(cmdId = cmdId)
            copy.copy(signature = CryptoBox.signString(kA.seedB64, copy.canonical()))
        } else draft
    }

    @Test
    fun lock_levels_labels_and_redirect() {
        assertEquals("DO", LockPolicyRules.level(isDo = true, adminActive = true))
        assertEquals("DO", LockPolicyRules.level(isDo = true, adminActive = false))
        assertEquals("DA_ONLY", LockPolicyRules.level(isDo = false, adminActive = true))
        assertEquals("NONE", LockPolicyRules.level(false, false))
        val doLabel = LockPolicyRules.labelForLevel("DO")
        val daLabel = LockPolicyRules.labelForLevel("DA_ONLY")
        val noneLabel = LockPolicyRules.labelForLevel("NONE")
        assertTrue(doLabel.isNotBlank() && daLabel.isNotBlank() && noneLabel.isNotBlank())
        assertNotEquals(doLabel, daLabel)
        assertNotEquals(daLabel, noneLabel)
        assertTrue(doLabel.contains("Lock Task"))
        assertTrue(daLabel.contains("lockNow") && daLabel.contains("HOME"))
        assertEquals(noneLabel, LockPolicyRules.labelForLevel("UNKNOWN"))

        assertTrue(LockPolicyRules.shouldRedirectActivity(true, false))
        assertFalse(LockPolicyRules.shouldRedirectActivity(true, true))
        assertFalse(LockPolicyRules.shouldRedirectActivity(false, false))
        assertFalse(LockPolicyRules.shouldRedirectActivity(false, true))
    }

    @Test
    fun verifier_ttl_cmdid_nonce_hard_bounds() {
        assertTrue(EnvelopeVerifier.verify(signed(ttlSec = 1L), "FAM", "B", active, now) is EnvelopeVerifier.Result.Ok)
        assertTrue(EnvelopeVerifier.verify(signed(ttlSec = 86_400L), "FAM", "B", active, now) is EnvelopeVerifier.Result.Ok)

        for (badTtl in listOf(0L, -5L, 86_401L)) {
            val r = EnvelopeVerifier.verify(signed(ttlSec = badTtl), "FAM", "B", active, now)
            assertTrue(r is EnvelopeVerifier.Result.Reject)
            assertEquals("invalid_ttl", (r as EnvelopeVerifier.Result.Reject).reason)
        }

        for (badCmd in listOf("short", "a".repeat(65), "cmd!bad99", "")) {
            val r = EnvelopeVerifier.verify(signed(cmdId = badCmd), "FAM", "B", active, now)
            assertEquals("invalid_cmd_id", (r as EnvelopeVerifier.Result.Reject).reason)
        }
        assertTrue(EnvelopeVerifier.verify(signed(cmdId = "a".repeat(8)), "FAM", "B", active, now) is EnvelopeVerifier.Result.Ok)
        assertTrue(EnvelopeVerifier.verify(signed(cmdId = "a".repeat(64)), "FAM", "B", active, now) is EnvelopeVerifier.Result.Ok)

        // nonce 规则：^[A-Za-z0-9_-]{12,64}$（旧测试 nonce 均满足，无需放宽）
        for (badNonce in listOf("", "n".repeat(11), "n".repeat(65), "nonce_with space", "nonce:colon")) {
            val r = EnvelopeVerifier.verify(signed(nonce = badNonce), "FAM", "B", active, now)
            assertEquals("invalid_nonce", (r as EnvelopeVerifier.Result.Reject).reason)
        }
        assertTrue(EnvelopeVerifier.verify(signed(nonce = "n".repeat(12)), "FAM", "B", active, now) is EnvelopeVerifier.Result.Ok)
        assertTrue(EnvelopeVerifier.verify(signed(nonce = "nonce_fixed_py_001"), "FAM", "B", active, now) is EnvelopeVerifier.Result.Ok)
    }

    @Test
    fun checkReplay_flag_controls_memory_replay_only() {
        val env = signed()
        // checkReplay=false 不检查也不写入 usedCmdIds：连调两次均 Ok，随后默认 checkReplay=true 首次仍 Ok
        assertTrue(EnvelopeVerifier.verify(env, "FAM", "B", active, now, checkReplay = false) is EnvelopeVerifier.Result.Ok)
        assertTrue(EnvelopeVerifier.verify(env, "FAM", "B", active, now, checkReplay = false) is EnvelopeVerifier.Result.Ok)
        assertTrue(EnvelopeVerifier.verify(env, "FAM", "B", active, now, checkReplay = true) is EnvelopeVerifier.Result.Ok)

        // checkReplay=true 已记账后，checkReplay=false 不读账本仍放行，但其余验签照常执行
        assertTrue(EnvelopeVerifier.verify(env, "FAM", "B", active, now, checkReplay = true) is EnvelopeVerifier.Result.Reject)
        assertTrue(EnvelopeVerifier.verify(env, "FAM", "B", active, now, checkReplay = false) is EnvelopeVerifier.Result.Ok)

        val badSig = env.copy(action = "wipe")
        assertTrue(EnvelopeVerifier.verify(badSig, "FAM", "B", active, now, checkReplay = false) is EnvelopeVerifier.Result.Reject)
        val other = signed()
        assertTrue(EnvelopeVerifier.verify(other, "OTHER_FAM", "B", active, now, checkReplay = false) is EnvelopeVerifier.Result.Reject)
    }
}
