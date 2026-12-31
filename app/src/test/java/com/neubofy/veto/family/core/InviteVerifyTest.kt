package com.neubofy.veto.family.core

import com.neubofy.veto.family.crypto.CryptoBox
import org.junit.Assert.*
import org.junit.Test

class InviteVerifyTest {
    private fun makeInvite(ttlMs: Long = 10 * 60_000L): InvitePayload {
        val kp = CryptoBox.generateEd25519()
        return InvitePayload.create("F_test", "测试家庭", "M_inviter", "红米", kp.pubB64, kp.seedB64, listOf("http://192.168.2.101:18765"), ttlMs)
    }

    @Test
    fun freshInvite_passes() {
        val inv = makeInvite()
        assertNull(InvitePayload.verifyReason(inv, System.currentTimeMillis()))
    }

    @Test
    fun moderateClockSkew_doesNotCauseFalseExpiry() {
        val now = System.currentTimeMillis()
        val inv = makeInvite(10 * 60_000L)
        // Scanner phone clock is 2 minutes AHEAD of issuer clock
        assertNull(InvitePayload.verifyReason(inv, now + 2 * 60_000L))
        // Issuer clock is ahead (scanner clock 8 min BEHIND) - 10min invite should still pass within skew
        assertNull(InvitePayload.verifyReason(inv, now - 8 * 60_000L))
    }

    @Test
    fun genuinelyExpired_reportsExpiredReason() {
        val now = System.currentTimeMillis()
        val inv = makeInvite(10 * 60_000L)
        val r = InvitePayload.verifyReason(inv, now + 20 * 60_000L)
        assertNotNull(r)
        assertTrue(r!!.contains("已过期"))
    }

    @Test
    fun hugeClockSkew_reportsClockReasonNotMisleadingExpired() {
        val now = System.currentTimeMillis()
        val inv = makeInvite(10 * 60_000L)
        // Scanner clock 30 minutes ahead
        val r = InvitePayload.verifyReason(inv, now + 30 * 60_000L)
        assertNotNull(r)
        assertTrue(r!!.contains("时间"))
    }

    @Test
    fun tamperedContent_reportsSignatureReasonNotExpired() {
        val inv = makeInvite().copy(familyName = "被篡改的家庭名")
        val r = InvitePayload.verifyReason(inv, System.currentTimeMillis())
        assertNotNull(r)
        assertTrue(r!!.contains("签名"))
    }

    @Test
    fun compactAndJsonRoundTrip_bothPassVerify() {
        val now = System.currentTimeMillis()
        val inv = makeInvite()
        val fromCompact = InvitePayload.fromCompactCode(inv.toCompactCode())
        val fromJson = InvitePayload.fromCompactCode(inv.toJson().toString())
        assertNull(InvitePayload.verifyReason(fromCompact, now))
        assertNull(InvitePayload.verifyReason(fromJson, now))
    }
}
