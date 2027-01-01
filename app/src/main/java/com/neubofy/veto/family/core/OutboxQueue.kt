package com.neubofy.veto.family.core

data class OutboxItem(val msgId: String, val targetId: String, val packetJson: String, val expiresAtMs: Long)

class OutboxQueue(
    initial: List<OutboxItem> = emptyList(),
    val maxPerTarget: Int = 100,
    val maxTotal: Int = 500
) {
    private val items = ArrayList<OutboxItem>()

    init {
        for (it in initial) {
            if (items.none { existing -> existing.msgId == it.msgId }) items.add(it)
        }
    }

    fun enqueue(item: OutboxItem): Boolean {
        if (items.any { it.msgId == item.msgId }) return false
        items.add(item)
        // 配额超限优先淘汰同目标最早入队项，再按全局 FIFO 收敛总上限
        while (items.count { it.targetId == item.targetId } > maxPerTarget) {
            val oldestIdx = items.indexOfFirst { it.targetId == item.targetId }
            if (oldestIdx < 0) break
            items.removeAt(oldestIdx)
        }
        while (items.size > maxTotal && items.isNotEmpty()) {
            items.removeAt(0)
        }
        return true
    }

    fun due(nowMs: Long, limit: Int = 20): List<OutboxItem> =
        items.filter { it.expiresAtMs > nowMs }.take(maxOf(0, limit))

    fun remove(ids: Collection<String>): Int {
        val idSet = ids.toSet()
        val before = items.size
        items.removeAll { it.msgId in idSet }
        return before - items.size
    }

    fun pruneExpired(nowMs: Long): Int {
        val before = items.size
        items.removeAll { it.expiresAtMs <= nowMs }
        return before - items.size
    }

    fun all(): List<OutboxItem> = ArrayList(items)
}

object BackoffPolicy {
    fun nextDelayMs(failCount: Int, jitterFactor: Double = 1.0): Long {
        if (failCount <= 0) return 0L
        val base = minOf(60_000L, 2_000L shl minOf(failCount - 1, 5))
        return (base * jitterFactor).toLong()
    }
}
