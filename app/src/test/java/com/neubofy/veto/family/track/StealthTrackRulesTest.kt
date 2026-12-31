package com.neubofy.veto.family.track

import org.junit.Assert.*
import org.junit.Test

class StealthTrackRulesTest {
    @Test
    fun intervalClampedTo20To1800WithDefault30() {
        assertEquals(30, StealthTrackRules.normalizeIntervalSec(null))
        assertEquals(20, StealthTrackRules.normalizeIntervalSec(1))
        assertEquals(20, StealthTrackRules.normalizeIntervalSec(19))
        assertEquals(20, StealthTrackRules.normalizeIntervalSec(20))
        assertEquals(30, StealthTrackRules.normalizeIntervalSec(30))
        assertEquals(1800, StealthTrackRules.normalizeIntervalSec(1800))
        assertEquals(1800, StealthTrackRules.normalizeIntervalSec(1801))
        assertEquals(1800, StealthTrackRules.normalizeIntervalSec(99999))
    }

    @Test
    fun parseIntervalFromParams() {
        assertEquals(30, StealthTrackRules.parseIntervalSec(emptyMap()))
        assertEquals(45, StealthTrackRules.parseIntervalSec(mapOf("intervalSec" to "45")))
        assertEquals(20, StealthTrackRules.parseIntervalSec(mapOf("intervalSec" to "5")))
        assertEquals(30, StealthTrackRules.parseIntervalSec(mapOf("intervalSec" to "abc")))
    }

    @Test
    fun durationClampedTo5MinAnd12HoursWithDefault60() {
        assertEquals(60, StealthTrackRules.normalizeDurationMin(null))
        assertEquals(5, StealthTrackRules.normalizeDurationMin(0))
        assertEquals(5, StealthTrackRules.normalizeDurationMin(4))
        assertEquals(5, StealthTrackRules.normalizeDurationMin(5))
        assertEquals(720, StealthTrackRules.normalizeDurationMin(720))
        assertEquals(720, StealthTrackRules.normalizeDurationMin(721))
        assertEquals(720, StealthTrackRules.normalizeDurationMin(10000))

        val now = 1_000_000_000L
        assertEquals(now + 60 * 60_000L, StealthTrackRules.computeUntilMs(now, 60))
        assertEquals(now + 5 * 60_000L, StealthTrackRules.computeUntilMs(now, 1))
        assertEquals(now + 720 * 60_000L, StealthTrackRules.computeUntilMs(now, 9999))
    }

    @Test
    fun withPhotoAndPhotoEveryRules() {
        assertFalse(StealthTrackRules.parseWithPhoto(emptyMap()))
        assertFalse(StealthTrackRules.parseWithPhoto(mapOf("withPhoto" to "0")))
        assertFalse(StealthTrackRules.parseWithPhoto(mapOf("withPhoto" to "true")))
        assertTrue(StealthTrackRules.parseWithPhoto(mapOf("withPhoto" to "1")))

        assertEquals(0L, StealthTrackRules.normalizePhotoEverySec(30, false, null))
        assertEquals(0L, StealthTrackRules.normalizePhotoEverySec(30, false, 120L))
        assertEquals(30L, StealthTrackRules.normalizePhotoEverySec(30, true, null))
        assertEquals(0L, StealthTrackRules.normalizePhotoEverySec(30, true, 0L))
        assertEquals(0L, StealthTrackRules.normalizePhotoEverySec(30, true, -5L))
        assertEquals(90L, StealthTrackRules.normalizePhotoEverySec(30, true, 90L))

        assertEquals(0L, StealthTrackRules.parsePhotoEverySec(mapOf("photoEverySec" to "0"), 30, true))
        assertEquals(30L, StealthTrackRules.parsePhotoEverySec(mapOf("photoEverySec" to ""), 30, true))
        assertEquals(30L, StealthTrackRules.parsePhotoEverySec(mapOf("photoEverySec" to ""), 30, true))
        assertEquals(120L, StealthTrackRules.parsePhotoEverySec(mapOf("photoEverySec" to "120"), 30, true))
    }

    @Test
    fun expiryAndShouldPhotoBoundaries() {
        assertTrue(StealthTrackRules.isTrackExpired(0L, 100L))
        assertTrue(StealthTrackRules.isTrackExpired(-1L, 100L))
        assertFalse(StealthTrackRules.isTrackExpired(10_000L, 9_999L))
        assertTrue(StealthTrackRules.isTrackExpired(10_000L, 10_000L))
        assertTrue(StealthTrackRules.isTrackExpired(10_000L, 10_001L))

        assertFalse(StealthTrackRules.shouldTakePhoto(false, 30L, 0L, 100_000L))
        assertFalse(StealthTrackRules.shouldTakePhoto(true, 0L, 0L, 100_000L))
        assertTrue(StealthTrackRules.shouldTakePhoto(true, 60L, 0L, 100_000L))
        assertFalse(StealthTrackRules.shouldTakePhoto(true, 60L, 50_000L, 100_000L))
        assertTrue(StealthTrackRules.shouldTakePhoto(true, 60L, 40_000L, 100_000L))
    }

    @Test
    fun neverAcceptZeroZeroOrOutOfRangeCoords() {
        assertFalse(StealthTrackRules.isValidLatLon(0.0, 0.0))
        assertFalse(StealthTrackRules.isValidLatLon(91.0, 120.0))
        assertFalse(StealthTrackRules.isValidLatLon(39.9, -181.0))
        assertTrue(StealthTrackRules.isValidLatLon(39.9042, 116.4074))
        assertTrue(StealthTrackRules.isValidLatLon(0.0, 116.4))
    }
}
