package com.neubofy.veto.family.core

object PresencePolicy {
    const val ONLINE_TIMEOUT_MS: Long = 60_000L

    fun isOnline(nowMs: Long, lastSeenMs: Long): Boolean =
        lastSeenMs > 0 && nowMs - lastSeenMs <= ONLINE_TIMEOUT_MS

    fun mergeLastSeen(aMs: Long, bMs: Long): Long = maxOf(aMs, bMs)
}
