package com.neubofy.veto.family.core

import java.util.concurrent.ConcurrentHashMap

data class ResultItem(
    val type: String,
    val payload: String,
    val ts: Long = System.currentTimeMillis()
)

data class TaskMedia(
    val mediaId: String,
    val kind: String,
    val filePath: String,
    val token: String
)

data class TaskState(
    val taskId: String,
    @Volatile var status: String = "running",
    val items: MutableList<ResultItem> = ArrayList(),
    val media: MutableList<TaskMedia> = ArrayList(),
    @Volatile var createdAt: Long = System.currentTimeMillis(),
    @Volatile var finishedAt: Long = 0L
)

private object CryptoBoxRandom {
    fun token(): String = com.neubofy.veto.family.crypto.CryptoBox.randomToken(8)
}

object TaskRegistry {
    private val tasks = ConcurrentHashMap<String, TaskState>()
    private val lock = Any()

    fun register(taskId: String) {
        tasks[taskId] = TaskState(taskId)
    }

    fun addResult(taskId: String, type: String, payload: String) {
        synchronized(lock) {
            val st = tasks.getOrPut(taskId) { TaskState(taskId) }
            // Deduplicate identical consecutive messages within 3 seconds (legacy dummy activities echo once)
            val last = st.items.lastOrNull()
            if (last != null && last.type == type && last.payload == payload && st.items.size > 1) {
                if (type == "message") return
            }
            st.items.add(ResultItem(type, payload))
        }
    }

    fun addMedia(taskId: String, kind: String, filePath: String) {
        synchronized(lock) {
            val st = tasks.getOrPut(taskId) { TaskState(taskId) }
            val id = java.io.File(filePath).name.hashCode().toString().replace("-", "") + "_" + st.media.size
            st.media.add(TaskMedia(id, kind, filePath, CryptoBoxRandom.token()))
        }
    }

    fun registerMedia(taskId: String, mediaId: String, kind: String, filePath: String) {
        synchronized(lock) {
            val st = tasks.getOrPut(taskId) { TaskState(taskId) }
            if (st.media.none { it.mediaId == mediaId }) st.media.add(TaskMedia(mediaId, kind, filePath, CryptoBoxRandom.token()))
        }
    }

    fun findMedia(taskId: String, mediaId: String, token: String): TaskMedia? {
        val st = tasks[taskId] ?: return null
        return synchronized(lock) { st.media.firstOrNull { it.mediaId == mediaId && it.token == token } }
    }

    fun complete(taskId: String, status: String = "ok") {
        val st = tasks[taskId] ?: return
        st.status = status
        st.finishedAt = System.currentTimeMillis()
    }

    fun snapshot(taskId: String): TaskState? {
        val st = tasks[taskId] ?: return null
        return synchronized(lock) {
            TaskState(
                taskId = st.taskId,
                status = st.status,
                items = st.items.toList().toMutableList(),
                media = st.media.toMutableList(),
                createdAt = st.createdAt,
                finishedAt = st.finishedAt
            )
        }
    }

    fun pruneOld() {
        val cutoff = System.currentTimeMillis() - 30 * 60_000L
        tasks.entries.removeIf { it.value.createdAt < cutoff }
    }
}
