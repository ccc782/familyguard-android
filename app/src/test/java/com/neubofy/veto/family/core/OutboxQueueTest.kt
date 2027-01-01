package com.neubofy.veto.family.core

import org.junit.Assert.*
import org.junit.Test

class OutboxQueueTest {
    private fun item(id: String, target: String = "T1", exp: Long = 10_000L) =
        OutboxItem(id, target, "{\"id\":\"$id\"}", exp)

    @Test
    fun enqueue_dedup_and_fifo_due() {
        val q = OutboxQueue()
        assertEquals(100, q.maxPerTarget)
        assertEquals(500, q.maxTotal)
        assertTrue(q.enqueue(item("m1", exp = 5_000)))
        assertFalse(q.enqueue(item("m1", target = "T2", exp = 50_000)))
        assertEquals(1, q.all().size)
        assertEquals("""{"id":"m1"}""", q.all()[0].packetJson)

        q.enqueue(item("m2"))
        q.enqueue(item("m3", exp = 2_000))
        assertEquals(listOf("m1", "m2"), q.due(2_000).map { it.msgId })
        assertEquals(listOf("m1"), q.due(2_000, limit = 1).map { it.msgId })
        assertTrue(q.due(2_000, limit = 0).isEmpty())
    }

    @Test
    fun quota_eviction_per_target_then_global() {
        val q = OutboxQueue(maxPerTarget = 2, maxTotal = 4)
        q.enqueue(item("a1", "A"))
        q.enqueue(item("b1", "B"))
        q.enqueue(item("a2", "A"))
        q.enqueue(item("a3", "A"))
        assertEquals(listOf("b1", "a2", "a3"), q.all().map { it.msgId })

        q.enqueue(item("b2", "B"))
        assertEquals(listOf("b1", "a2", "a3", "b2"), q.all().map { it.msgId })
        q.enqueue(item("b3", "B"))
        assertEquals(listOf("a2", "a3", "b2", "b3"), q.all().map { it.msgId })

        val q2 = OutboxQueue(maxPerTarget = 10, maxTotal = 3)
        q2.enqueue(item("x1", "A"))
        q2.enqueue(item("x2", "B"))
        q2.enqueue(item("x3", "C"))
        q2.enqueue(item("x4", "A"))
        assertEquals(listOf("x2", "x3", "x4"), q2.all().map { it.msgId })
    }

    @Test
    fun remove_pruneExpired_and_copy_semantics() {
        val q = OutboxQueue(listOf(item("1", exp = 100), item("2", exp = 200), item("3", exp = 300)))
        assertEquals(1, q.remove(listOf("1", "missing")))
        assertEquals(0, q.remove(listOf("nonexist")))
        assertEquals(1, q.pruneExpired(200L))
        assertEquals(listOf("3"), q.all().map { it.msgId })
        val copy = q.all().toMutableList()
        copy.clear()
        assertEquals(1, q.all().size)
    }

    @Test
    fun backoff_exact_sequence_and_jitter() {
        assertEquals(0L, BackoffPolicy.nextDelayMs(0))
        assertEquals(0L, BackoffPolicy.nextDelayMs(-3))
        val expected = listOf(2000L, 4000L, 8000L, 16000L, 32000L, 60000L, 60000L, 60000L)
        for (i in 1..8) assertEquals(expected[i - 1], BackoffPolicy.nextDelayMs(i))
        assertEquals(1000L, BackoffPolicy.nextDelayMs(1, jitterFactor = 0.5))
        assertEquals(6000L, BackoffPolicy.nextDelayMs(2, jitterFactor = 1.5))
    }
}
