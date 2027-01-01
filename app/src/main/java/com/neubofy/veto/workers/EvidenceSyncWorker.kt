/*
 * 网络恢复后的证据/指令补发（AndroidX WorkManager，Apache-2.0）。
 *
 * 定位：只做「离线堆积物的持久重试」，绝不承担实时通信（实时通信用中继长轮询）。
 * 约束：仅在联网时执行；失败按指数退避重试；唯一任务名避免重复排队。
 */
package com.neubofy.veto.workers

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.neubofy.veto.family.core.FamilyEngine
import com.neubofy.veto.family.core.SecureEventStore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

class EvidenceSyncWorker(
    private val context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            val rounds = withTimeoutOrNull(60_000L) {
                FamilyEngine.get(context).runSyncRound()
            }
            if (rounds == null) {
                // 超时视为网络仍不稳定，交给 WorkManager 退避重试
                SecureEventStore.putSyncState(context, "last_sync_result", "timeout")
                Result.retry()
            } else {
                SecureEventStore.putSyncState(context, "last_sync_result", "ok:$rounds")
                Result.success()
            }
        } catch (e: Exception) {
            SecureEventStore.putSyncState(context, "last_sync_result", "error:${e.message}")
            Result.retry()
        }
    }

    companion object {
        private const val UNIQUE_NAME = "familyguard_evidence_sync"

        /** 唯一任务 + 指数退避；重复触发不会堆积，只保留最新一次。 */
        fun enqueue(ctx: Context) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<EvidenceSyncWorker>()
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build()
                    )
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
                WorkManager.getInstance(ctx.applicationContext)
                    .enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.REPLACE, request)
            }
        }
    }
}
