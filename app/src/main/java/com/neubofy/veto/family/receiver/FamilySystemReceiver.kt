package com.neubofy.veto.family.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.neubofy.veto.family.core.*
import com.neubofy.veto.family.lock.LockController
import com.neubofy.veto.family.net.PeerClient
import com.neubofy.veto.family.service.FamilyLinkService
import com.neubofy.veto.family.triggers.TriggerCoordinator
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class FamilySystemReceiver : BroadcastReceiver() {
    private val bgScope = CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val ctx = context.applicationContext
        val store = FamilyStore.get(ctx)
        val um = ctx.getSystemService(Context.USER_SERVICE) as android.os.UserManager
        val userUnlocked = try { um.isUserUnlocked } catch (_: Exception) { true }

        when (action) {
            "android.intent.action.LOCKED_BOOT_COMPLETED",
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Engage lock from DP storage FIRST — never depends on CE storage, works before password unlock
                if (store.isLocked) LockController.engageLock(ctx, silentTrack = true)
                // Start link service (it self-gates CE engine until user unlock)
                FamilyLinkService.start(ctx)
                if (userUnlocked) {
                    store.mirrorLockSettingsToDp()
                    if (action != Intent.ACTION_MY_PACKAGE_REPLACED) {
                        scopeExec {
                            kotlinx.coroutines.delay(if (action == Intent.ACTION_USER_UNLOCKED) 1500L else 6000L)
                            if (action == Intent.ACTION_USER_UNLOCKED && !(store.isLocked || store.guardActive)) return@scopeExec
                            EvidenceHub.get(ctx).quickLocationReport(ctx, if (action == Intent.ACTION_USER_UNLOCKED) "user_unlocked_boot_report" else "boot_up")
                        }
                    }
                }
            }

            "android.intent.action.SIM_STATE_CHANGED" -> {
                val state = intent.getStringExtra("ss") ?: ""
                if (state == "ABSENT" || state == "PERM_DISABLED") {
                    FamilyLinkService.start(ctx)
                    // 防空卡误锁：从未插过卡且当前所有卡槽都无 SIM 时，ABSENT/PERM_DISABLED 属正常硬件状态不锁机不取证
                    val stillHasAnySim = try { SimInfoReader.snapshot(ctx).rawSimCount > 0 } catch (_: Exception) { false }
                    val everHadSim = store.getSetting("sim_ever_present", "0") == "1"
                    if (stillHasAnySim || everHadSim) {
                        if (store.getSetting("sim_lock_auto", "1") == "1") LockController.engageLock(ctx, silentTrack = true)
                        if (userUnlocked) {
                            TriggerCoordinator.get(ctx).firePipeline("sim_removed", "sim_removed_manifest", cooldownSec = 120, force = true, includeAudioSnippet = false)
                        }
                    }
                } else if (state == "READY" || state == "LOADED") {
                    FamilyLinkService.start(ctx)
                }
            }

            Intent.ACTION_SHUTDOWN,
            "android.intent.action.QUICKBOOT_POWEROFF",
            "com.htc.intent.action.QUICKBOOT_POWEROFF" -> {
                store.markCleanShutdown()
                if (!userUnlocked) return
                // Broadcast shutdown last-location packet to family peers within ~2s budget; send text only, no media uploads
                val pendingResult = goAsync()
                scopeExec {
                    try {
                        val engine = FamilyEngine.get(ctx)
                        val latJson = EvidenceHub.get(ctx).lastCachedLocationJson(ctx) ?: "{}"
                        val loc = org.json.JSONObject(latJson)
                        val locStr = if (loc.has("lat")) "%.5f,%.5f".format(loc.optDouble("lat"), loc.optDouble("lon")) else "最后已知坐标暂缺"
                        val env = CommandEnvelope.createSigned(
                            store.privateSeed(), store.familyId(), store.myMemberId(), "family_broadcast",
                            "alert_broadcast",
                            mapOf(
                                "title" to "【关机警报】${store.deviceName()} 正在关机",
                                "text" to "设备于 ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())} 收到关机信号。关机前最后坐标：$locStr，电量 ${com.neubofy.veto.utils.Utils.getBatteryLevel(ctx)}%。"
                            ),
                            ttlSec = 120L
                        )
                        val urls = store.allKnownPeerUrls().toList()
                        val pool = Executors.newFixedThreadPool(minOf(8, maxOf(1, urls.size)))
                        try {
                            val futures = urls.map { u ->
                                pool.submit {
                                    PeerClient.post(u, "/api/v1/alert", env.toJson().toString().toByteArray(), connectTimeoutMs = 800, readTimeoutMs = 1000)
                                }
                            }
                            futures.forEach { try { it.get(1800, TimeUnit.MILLISECONDS) } catch (_: Exception) {} }
                        } finally {
                            pool.shutdownNow()
                        }
                    } catch (_: Exception) {
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    private fun scopeExec(block: suspend () -> Unit) {
        bgScope.launch { block() }
    }
}
