package com.neubofy.veto.family.core

import org.junit.Assert.*
import org.junit.Test

class ReplayBookTest {
    @Test
    fun claim_rejects_unexpired_and_allows_after_expiry() {
        val book = ReplayBook()
        val now = 1_000_000L
        assertTrue(book.claim("A", "cmd12345", now + 60_000L, now))
        assertFalse(book.claim("A", "cmd12345", now + 120_000L, now + 1_000L))
        assertEquals(now + 60_000L, book.snapshot()["A:cmd12345"])
        assertTrue(book.claim("B", "cmd12345", now + 60_000L, now + 1_000L))
        assertTrue(book.claim("A", "cmd12345", now + 300_000L, now + 60_000L))
    }

    @Test
    fun prune_removes_expired_and_snapshot_is_independent() {
        val book = ReplayBook(mapOf("a:1" to 100L, "b:2" to 200L, "c:3" to 300L))
        book.prune(200L)
        val snap = book.snapshot()
        assertEquals(setOf("c:3"), snap.keys)
        @Suppress("UNCHECKED_CAST")
        (snap as MutableMap<String, Long>)["hack:1"] = 999L
        assertEquals(1, book.snapshot().size)
    }

    @Test
    fun max_entries_cap_evicts_smallest_retain_until() {
        assertEquals(10_000, ReplayBook.MAX_ENTRIES)
        val initial = HashMap<String, Long>()
        for (i in 0 until 10_001) initial["s$i:c$i"] = 100_000L + i
        val book = ReplayBook(initial)
        assertTrue(book.claim("new", "k", retainUntilMs = 1_000_001L, nowMs = 1L))
        assertEquals(10_000, book.snapshot().size)
        assertFalse(book.snapshot().containsKey("s0:c0"))
        assertTrue(book.snapshot().containsKey("new:k"))

        val fresh = ReplayBook()
        val base = 50_000L
        for (i in 0 until 10_005) {
            fresh.claim("S", "cmd_$i", base + 1_000_000L + i, base)
        }
        assertEquals(10_000, fresh.snapshot().size)
    }
}
