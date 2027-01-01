package com.neubofy.veto.family.core

import org.junit.Assert.*
import org.junit.Test

class RiskEngineTest {

    @Test
    fun offline_alone_never_auto_locks() {
        // 红线：不能仅因断网就锁机
        val r = RiskEngine.assess(RiskInput(signals = setOf(RiskSignal.OFFLINE_LONG)))
        assertEquals(10, r.score)
        assertEquals(RiskLevel.SAFE, r.level)
        assertFalse(r.shouldAutoLock)
    }

    @Test
    fun sim_removed_ignored_when_never_had_sim() {
        // 空副卡槽 ABSENT 不得计分，避免真我/红米误锁
        val r = RiskEngine.assess(RiskInput(signals = setOf(RiskSignal.SIM_REMOVED), everHadSim = false))
        assertEquals(0, r.score)
        assertFalse(r.shouldAutoLock)
        assertTrue(r.reasons.isEmpty())
    }

    @Test
    fun sim_removed_counts_after_real_sim() {
        val r = RiskEngine.assess(RiskInput(signals = setOf(RiskSignal.SIM_REMOVED), everHadSim = true))
        assertEquals(45, r.score)
        assertEquals(RiskLevel.SUSPICIOUS, r.level)
        assertFalse(r.shouldAutoLock) // 单信号不自动锁，保持现有显式规则行为
        assertTrue(r.shouldCapture)
    }

    @Test
    fun multi_signal_escalates_to_auto_lock() {
        val r = RiskEngine.assess(
            RiskInput(
                signals = setOf(RiskSignal.SIM_REMOVED, RiskSignal.NEW_NETWORK, RiskSignal.UNLOCK_FAIL_STREAK),
                everHadSim = true
            )
        )
        assertEquals(95, r.score)
        assertEquals(RiskLevel.CRITICAL, r.level)
        assertTrue(r.shouldAutoLock)
        assertTrue(r.shouldCapture)
        assertEquals(3, r.reasons.size)
    }

    @Test
    fun locked_state_adds_ten_and_guard_adds_five() {
        val locked = RiskEngine.assess(RiskInput(signals = setOf(RiskSignal.SIM_SWAPPED), everHadSim = true, isLocked = true))
        assertEquals(60, locked.score)
        assertEquals(RiskLevel.HIGH, locked.level)
        assertFalse(locked.shouldAutoLock) // 已锁机无需重复锁定

        val guard = RiskEngine.assess(RiskInput(signals = setOf(RiskSignal.SIM_SWAPPED), everHadSim = true, guardActive = true))
        assertEquals(55, guard.score)
        assertEquals(RiskLevel.HIGH, guard.level)
    }

    @Test
    fun thresholds_are_stable() {
        assertEquals(80, RiskEngine.AUTO_LOCK_THRESHOLD)
        assertEquals(55, RiskEngine.HIGH_THRESHOLD)
        assertEquals(20, RiskEngine.SUSPICIOUS_THRESHOLD)
        val safe = RiskEngine.assess(RiskInput(signals = setOf(RiskSignal.NEW_NETWORK)))
        assertEquals(15, safe.score)
        assertEquals(RiskLevel.SAFE, safe.level)
        assertFalse(safe.shouldCapture)
    }

    @Test
    fun every_signal_has_chinese_label() {
        for (s in RiskSignal.values()) {
            assertTrue(RiskEngine.labelOf(s).isNotBlank())
        }
    }
}
