package com.neubofy.veto.family.core

/** 纯 JVM 防重放账本：键为 senderId:cmdId，到期即视为已过期可重新认领。 */
class ReplayBook(entries: Map<String, Long> = emptyMap()) {
    private val entriesMap = HashMap(entries)

    fun claim(senderId: String, cmdId: String, retainUntilMs: Long, nowMs: Long): Boolean {
        val key = "$senderId:$cmdId"
        val existing = entriesMap[key]
        if (existing != null && existing > nowMs) return false
        entriesMap[key] = retainUntilMs
        prune(nowMs)
        return true
    }

    fun snapshot(): Map<String, Long> = HashMap(entriesMap)

    fun prune(nowMs: Long) {
        val it = entriesMap.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value <= nowMs) it.remove()
        }
        if (entriesMap.size > MAX_ENTRIES) {
            val excess = entriesMap.size - MAX_ENTRIES
            entriesMap.entries.sortedBy { it.value }.take(excess).forEach { entriesMap.remove(it.key) }
        }
    }

    companion object { const val MAX_ENTRIES = 10_000 }
}
