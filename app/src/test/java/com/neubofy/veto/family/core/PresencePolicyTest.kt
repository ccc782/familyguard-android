package com.neubofy.veto.family.core

import org.junit.Assert.*
import org.junit.Test

class PresencePolicyTest {
    @Test
    fun online_boundary_60s() {
        assertEquals(60_000L, PresencePolicy.ONLINE_TIMEOUT_MS)
        val now = 1_000_000L
        assertFalse(PresencePolicy.isOnline(now, 0L))
        assertFalse(PresencePolicy.isOnline(now, -1L))
        assertTrue(PresencePolicy.isOnline(now, now - 60_000L))
        assertFalse(PresencePolicy.isOnline(now, now - 60_001L))
        assertTrue(PresencePolicy.isOnline(now, now))
    }

    @Test
    fun merge_last_seen_takes_max() {
        assertEquals(200L, PresencePolicy.mergeLastSeen(100L, 200L))
        assertEquals(200L, PresencePolicy.mergeLastSeen(200L, 100L))
        assertEquals(0L, PresencePolicy.mergeLastSeen(0L, 0L))
    }
}
