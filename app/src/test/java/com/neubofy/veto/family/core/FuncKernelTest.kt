package com.neubofy.veto.family.core

import com.neubofy.veto.family.capture.CaptureEngine
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FuncKernelTest {

    @Test
    fun shouldSwitchSourceForSilence_checksWarmupAndFlag() {
        assertTrue(CaptureEngine.shouldSwitchSourceForSilence(1500L, true))
        assertFalse(CaptureEngine.shouldSwitchSourceForSilence(1200L, true))
        assertFalse(CaptureEngine.shouldSwitchSourceForSilence(2000L, false))
    }

    @Test
    fun isBlackImageStats_pureBlack_returnsTrue() {
        assertTrue(CaptureEngine.isBlackImageStats(0.0, 0))
        assertTrue(CaptureEngine.isBlackImageStats(0.1, 2))
    }

    @Test
    fun isBlackImageStats_normalScene_returnsFalse() {
        assertFalse(CaptureEngine.isBlackImageStats(35.0, 255))
        assertFalse(CaptureEngine.isBlackImageStats(12.0, 80))
        // Very dark scene with real sensor noise (not a dead frame) should not loop retry as black bug
        assertFalse(CaptureEngine.isBlackImageStats(0.7, 6))
    }

    @Test
    fun isBlackImageStats_boundaryValues_areCorrect() {
        assertFalse(CaptureEngine.isBlackImageStats(0.2, 1))
        assertTrue(CaptureEngine.isBlackImageStats(0.19, 2))
        assertFalse(CaptureEngine.isBlackImageStats(0.1, 3))
    }

    @Test
    fun shouldFireInterruption_withinCooldown_returnsFalse() {
        assertFalse(CaptureEngine.shouldFireInterruption(10_000L, 12_000L))
        assertFalse(CaptureEngine.shouldFireInterruption(10_000L, 17_999L, 8000L))
    }

    @Test
    fun shouldFireInterruption_afterCooldown_returnsTrue() {
        assertTrue(CaptureEngine.shouldFireInterruption(10_000L, 18_000L))
        assertTrue(CaptureEngine.shouldFireInterruption(10_000L, 20_000L))
    }

    @Test
    fun shouldFireInterruption_customCooldown_boundaryInclusive() {
        assertFalse(CaptureEngine.shouldFireInterruption(1000L, 2499L, 1500L))
        assertTrue(CaptureEngine.shouldFireInterruption(1000L, 2500L, 1500L))
    }
}
