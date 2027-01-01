package com.neubofy.veto.family.service

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import com.neubofy.veto.R
import com.neubofy.veto.family.capture.CaptureEngine
import com.neubofy.veto.family.core.*
import com.neubofy.veto.family.lock.LockController
import com.neubofy.veto.family.lock.SirenService
import com.neubofy.veto.family.net.RelayManager
import com.neubofy.veto.family.recovery.RecoveryManager
import com.neubofy.veto.family.ui.LockMachineActivity
import com.neubofy.veto.family.triggers.TriggerCoordinator
import kotlinx.coroutines.*
import java.io.File

class FamilyLinkService : LifecycleService() {
    companion object {
        @Volatile var instance: FamilyLinkService? = null
            private set
        const val ACTION_START = "com.neubofy.veto.family.LINK_START"
        const val ACTION_TRIGGER = "com.neubofy.veto.family.LINK_TRIGGER"
        const val EXTRA_REASON = "extra_reason"
        const val EXTRA_CATEGORY = "extra_cat"
        private const val NOTIF_ID = 19631
        private const val CH_ID = "family_guard_link"

        fun start(ctx: Context) {
            try {
                val i = Intent(ctx, FamilyLinkService::class.java).setAction(ACTION_START)
                androidx.core.content.ContextCompat.startForegroundService(ctx, i)
            } catch (_: Exception) {}
        }

        fun trigger(ctx: Context, reason: String, category: String) {
            start(ctx)
            try {
                ctx.startService(Intent(ctx, FamilyLinkService::class.java).setAction(ACTION_TRIGGER)
                    .putExtra(EXTRA_REASON, reason).putExtra(EXTRA_CATEGORY, category))
            } catch (_: Exception) {}
        }

        fun promoteForCapture(svc: FamilyLinkService, wantAudio: Boolean) {
            svc.updateForegroundTypes(captureCamera = true, captureMic = wantAudio)
        }

        fun restoreBaseForeground(svc: FamilyLinkService) {
            svc.updateForegroundTypes(captureCamera = false, captureMic = false)
        }
    }

    private val svcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var continuousJob: Job? = null
    private var housekeepingJob: Job? = null
    private var lockGuardJob: Job? = null
    private var lastHeartbeatSentMs = 0L
    private var registeredTriggers = false

    @Volatile private var componentsInitialized = false
    private var unlockReceiverRegistered = false

    private val unlockReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action == Intent.ACTION_USER_UNLOCKED) initializeFullComponents("user_unlocked")
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        promoteBase()
        val um = getSystemService(android.os.UserManager::class.java)
        if (um != null && um.isUserUnlocked) {
            initializeFullComponents("service_create")
        } else {
            // Direct Boot pre-unlock: ONLY touch Device Protected Storage and DO policies (never CE SharedPreferences)
            try { LockController.enforceLockPolicies(applicationContext) } catch (_: Exception) {}
            try {
                androidx.core.content.ContextCompat.registerReceiver(
                    this, unlockReceiver, android.content.IntentFilter(Intent.ACTION_USER_UNLOCKED),
                    androidx.core.content.ContextCompat.RECEIVER_EXPORTED
                )
                unlockReceiverRegistered = true
            } catch (_: Exception) {}
            housekeepingJob = svcScope.launch {
                while (isActive && !componentsInitialized) {
                    try { LockController.enforceLockPolicies(applicationContext) } catch (_: Exception) {}
                    delay(5000L)
                    if (um != null && um.isUserUnlocked) {
                        initializeFullComponents("poll_unlocked")
                    }
                }
            }
        }
    }

    private fun initializeFullComponents(source: String) {
        if (componentsInitialized) return
        synchronized(this) {
            if (componentsInitialized) return
            componentsInitialized = true
        }
        try { FamilyEngine.get(this).start() } catch (_: Exception) {}
        runCatching {
            RecoveryManager.get(applicationContext).transport = RecoveryManager.RecoveryTransport { target, action, params, ttl ->
                runCatching { FamilyEngine.get(applicationContext).sendSignedEnvelopeTo(target, action, params, ttl) }.getOrDefault(false)
            }
            RecoveryManager.get(applicationContext).restoreAndTick()
            RelayManager.get(applicationContext).apply {
                incomingHandler = { env ->
                    runCatching { FamilyEngine.get(applicationContext).acceptAndDispatchEnvelope(env) == null }.getOrDefault(false)
                }
                start()
            }
        }
        try { TriggerCoordinator.get(this).attach(); registeredTriggers = true } catch (_: Exception) {}
        try { checkPreviousBootIntegrity() } catch (_: Exception) {}
        try { startHousekeepingLoops() } catch (_: Exception) {}
        try {
            FamilyStore.get(this).mirrorLockSettingsToDp()
            FamilyStore.get(this).audit("service_up", "家庭守护后台服务已启动($source)", FamilyStore.get(this).myMemberId(), FamilyStore.get(this).deviceName())
        } catch (_: Exception) {}
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // 日常后台守护保持 IMPORTANCE_MIN 最低存在感（锁屏不显示、状态栏不出小图标、抽屉折叠底部），不惊动旁人；
        // 锁机警报与防盗告警走独立的 SirenService 音频流和 family_alerts 高优先级渠道，不受影响。
        // 注意：若系统已存在同名渠道，Android 会保留用户已见的重要性级别，此设置对新建渠道生效。
        nm.createNotificationChannel(NotificationChannel(CH_ID, "家庭守护运行服务", NotificationManager.IMPORTANCE_MIN).apply {
            enableVibration(false)
            setSound(null, null)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        })
    }

    private fun notificationIntent(): Intent {
        val target = if (FamilyStore.get(this).isLocked) LockMachineActivity::class.java else com.neubofy.veto.family.ui.FamilyActivity::class.java
        return Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    private fun baseNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, notificationIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH_ID)
            .setSmallIcon(R.drawable.ic_notifications)
            .setContentTitle("家庭守护运行中")
            .setContentText("保护您的设备与家庭互助")
            .setContentIntent(pi).setOngoing(true).setPriority(NotificationCompat.PRIORITY_MIN)
            .setSound(null)
            .setVibrate(longArrayOf(0L))
            .setOnlyAlertOnce(true)

            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
    }

    private fun promoteBase() {
        updateForegroundTypes(false, false)
    }

    private fun updateForegroundTypes(captureCamera: Boolean, captureMic: Boolean) {
        val n = baseNotification()
        try {
            var type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && captureCamera) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && captureMic) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceCompat.startForeground(this, NOTIF_ID, n, type)
            else startForeground(NOTIF_ID, n)
        } catch (_: Exception) {
            try { startForeground(NOTIF_ID, n) } catch (_: Exception) {}
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // Every startForegroundService() call requires startForeground() within timeout even if already foreground.
        try {
            if (com.neubofy.veto.family.capture.CaptureEngine.isRecording()) {
                updateForegroundTypes(true, true)
            } else {
                promoteBase()
            }
        } catch (_: Exception) {
            try { startForeground(NOTIF_ID, baseNotification()) } catch (_: Exception) {}
        }
        if (!componentsInitialized) {
            val um = getSystemService(android.os.UserManager::class.java)
            if (um != null && um.isUserUnlocked) initializeFullComponents("on_start_cmd")
            else {
                try { LockController.enforceLockPolicies(applicationContext) } catch (_: Exception) {}
                return START_STICKY
            }
        }
        when (intent?.action) {
            ACTION_TRIGGER -> {
                val reason = intent.getStringExtra(EXTRA_REASON) ?: "custom_trigger"
                val cat = intent.getStringExtra(EXTRA_CATEGORY) ?: reason
                svcScope.launch {
                    EvidenceHub.get(this@FamilyLinkService).triggerPipeline(
                        applicationContext, reason, category = cat, cooldownSec = 15L, includeAudioSnippet = false
                    )
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        housekeepingJob?.cancel()
        lockGuardJob?.cancel()
        continuousJob?.cancel()
        if (unlockReceiverRegistered) { try { unregisterReceiver(unlockReceiver) } catch (_: Exception) {}; unlockReceiverRegistered = false }
        if (registeredTriggers && componentsInitialized) { try { TriggerCoordinator.get(this).detach() } catch (_: Exception) {} }
        instance = null
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Reschedule self via AlarmManager watchdog if removed from recents
        LockWatchdog.schedule(this, 3000L)
        super.onTaskRemoved(rootIntent)
    }

    private fun checkPreviousBootIntegrity() {
        val store = FamilyStore.get(this)
        val bootId = readBootId()
        val prevBoot = store.readStoredBootId()
        val prevClean = store.readCleanShutdownFlag()
        store.markRuntimeActive(bootId)
        if (prevBoot != null && prevBoot != bootId && !prevClean) {
            store.audit("forced_poweroff", "检测到上次运行非正常关机（可能长按强制断电或断电）", store.myMemberId(), store.deviceName())
            svcScope.launch {
                delay(7000L) // allow radios to come up
                EvidenceHub.get(applicationContext).triggerPipeline(
                    applicationContext, "forced_poweroff_prev", category = "forced_poweroff_boot", cooldownSec = 60, force = true, includeAudioSnippet = false
                )
            }
        }
    }

    private fun readBootId(): String = try {
        File("/proc/sys/kernel/random/boot_id").readText().trim()
    } catch (_: Exception) { "unknown_boot" }

    private fun startHousekeepingLoops() {
        // 锁机 3s 轻量巡检：锁机中强制重拉策略，并驱动恢复申请重播/超时收敛
        lockGuardJob = svcScope.launch {
            val store = FamilyStore.get(applicationContext)
            var lockTick = 0
            while (isActive) {
                try {
                    if (store.isLocked) LockController.enforceLockPolicies(applicationContext)
                    if (lockTick % 2 == 0) RecoveryManager.get(applicationContext).restoreAndTick()
                    lockTick++
                } catch (_: Exception) {}
                delay(3_000L)
            }
        }

        // Lock watchdog + guard continuous capture / location tracking
        housekeepingJob = svcScope.launch {
            val store = FamilyStore.get(applicationContext)
            var tick = 0
            while (isActive) {
                try {
                    LockController.enforceLockPolicies(applicationContext)
                    if (store.isLocked || store.guardActive) {
                        LockController.ensureLocationSwitchOn(applicationContext)
                        // 日常防盗警戒绝不常驻 60s 循环录音（防止占死麦克风导致微信语音/通话/录像无声与绿点常亮）
                        if (store.isLocked) {
                            ensureContinuousRecording()
                        } else if (CaptureEngine.isContinuousRecording()) {
                            CaptureEngine.stopContinuousLoop()
                            continuousJob?.cancel()
                            continuousJob = null
                            if (!CaptureEngine.isRecording()) updateForegroundTypes(false, false)
                        }
                        ensureGuardLocationLoop()
                    } else {
                        // Only stop background rolling recorder; never kill a user/remote one-shot recording.
                        CaptureEngine.stopContinuousLoop()
                        if (continuousJob?.isActive == true) {
                            continuousJob?.cancel()
                            continuousJob = null
                            if (!CaptureEngine.isRecording()) updateForegroundTypes(false, false)
                        }
                    }
                    if (tick % 4 == 0) {
                        // Silence detection on peers that are supposed to be guarded/locked
                        checkSilentPeers(store)
                    }
                    if (tick % 12 == 0) {
                        // Daily doctor & weekly drill timestamps
                        checkDoctorAndDrill()
                    }
                    RecoveryManager.get(applicationContext).restoreAndTick()
                    val hbNow = System.currentTimeMillis()
                    val hbInterval = if (store.isLocked || store.guardActive) 15_000L else 30_000L
                    if (hbNow - lastHeartbeatSentMs >= hbInterval) {
                        lastHeartbeatSentMs = hbNow
                        sendHeartbeatFanout(store)
                    }
                    tick++
                } catch (_: Exception) {}
                delay(15_000L)
            }
        }

        // Peer sync heartbeat loop
        svcScope.launch {
            val store = FamilyStore.get(applicationContext)
            while (isActive) {
                try {
                    FamilyEngine.get(applicationContext).runSyncRound()
                } catch (_: Exception) {}
                delay(if (store.guardActive || store.isLocked) 15_000L else 30_000L)
            }
        }

        // Interruption callback -> run pipeline WITHOUT opening mic again (includeAudioSnippet=false breaks loop).
        // Never call stopAllRecording here: one-shot recordings must survive mic contention callbacks.
        CaptureEngine.onAudioInterruption = { rsn ->
            try {
                FamilyStore.get(applicationContext).audit(
                    "audio_silenced", "录音被抢占/静音：$rsn（仅触发无麦取证快照，不终止单次录音）",
                    FamilyStore.get(applicationContext).myMemberId(), FamilyStore.get(applicationContext).deviceName()
                )
            } catch (_: Exception) {}
            TriggerCoordinator.get(applicationContext).firePipeline("audio_silenced", "audio_silenced", cooldownSec = 45, includeAudioSnippet = false)
        }
    }

    private fun sendHeartbeatFanout(store: FamilyStore) {
        svcScope.launch {
            try {
                val params = LinkedHashMap<String, String>()
                params["battery"] = com.neubofy.veto.utils.Utils.getBatteryLevel(applicationContext).toString()
                params["locked"] = if (store.isLocked) "1" else "0"
                params["sirenOn"] = if (store.isSirenOn) "1" else "0"
                params["guardActive"] = if (store.guardActive) "1" else "0"
                val fix = LocationAndRadio.lastKnownFix(applicationContext)
                if (fix != null) {
                    params["lat"] = fix.lat.toString()
                    params["lon"] = fix.lon.toString()
                    params["accuracy"] = fix.accuracy.toString()
                }
                val targets = store.activeMembers().keys.filter { it != store.myMemberId() }
                for (mid in targets) {
                    runCatching { FamilyEngine.get(applicationContext).sendSignedEnvelopeTo(mid, "peer_heartbeat", params, 60L) }
                }
            } catch (_: Exception) {}
        }
    }

    private fun ensureContinuousRecording() {
        val store = FamilyStore.get(this)
        if (store.getSetting("continuous_audio_enabled", "1") != "1") return
        if (continuousJob?.isActive == true && CaptureEngine.isContinuousRecording()) return
        continuousJob?.cancel()
        updateForegroundTypes(false, true)
        continuousJob = svcScope.launch {
            updateForegroundTypes(true, true)
            CaptureEngine.runContinuousLoop(applicationContext) { seg ->
                // Save audio segment into a lightweight evidence package periodically so family gets rolling audio
                val now = System.currentTimeMillis()
                val lastSent = store.getSetting("last_audio_seg_upload", "0").toLongOrNull() ?: 0L
                if (now - lastSent > 180_000L && (store.isLocked || store.guardActive)) {
                    store.putSetting("last_audio_seg_upload", now.toString())
                    EvidenceHub.get(applicationContext).triggerPipeline(
                        applicationContext, "gps_pdr_move", category = "rolling_audio_pack", cooldownSec = 60, includeAudioSnippet = false
                    )
                }
            }
            updateForegroundTypes(false, false)
        }
    }

    private var lastLocSentTs = 0L
    private var lastLocSentLat = 0.0
    private var lastLocSentLon = 0.0
    private fun ensureGuardLocationLoop() {
        // Throttled lightweight location updates inside guard mode (every 30s or moved >40m)
        if (System.currentTimeMillis() - lastLocSentTs < 28_000L) return
        lastLocSentTs = System.currentTimeMillis()
        svcScope.launch {
            val fix = LocationAndRadio.freshFix(applicationContext, 7000L) ?: LocationAndRadio.lastKnownFix(applicationContext)
            if (fix != null) {
                EvidenceHub.get(applicationContext).cacheLastLocation(applicationContext, fix)
                val moved = if (lastLocSentLat != 0.0) GeoUtils.distanceMeters(lastLocSentLat, lastLocSentLon, fix.lat, fix.lon) else 999.0
                if (moved > 35.0) {
                    lastLocSentLat = fix.lat; lastLocSentLon = fix.lon
                    EvidenceHub.get(applicationContext).quickLocationReport(applicationContext, "gps_pdr_move")
                }
            }
        }
    }

    private fun checkSilentPeers(store: FamilyStore) {
        val now = System.currentTimeMillis()
        store.liveInfo.values.forEach { p ->
            if ((p.locked || p.guardActive) && p.lastSeenMs > 0 && now - p.lastSeenMs > 150_000L && !p.offlineAlertSent) {
                p.offlineAlertSent = true
                val locStr = if (p.lat != null && p.lon != null) "%.5f, %.5f".format(p.lat, p.lon) else "未知坐标"
                val msg = "「${p.deviceName.ifBlank { p.memberId.take(8) }}」已 ${(now - p.lastSeenMs) / 1000}s 无心跳，最后坐标 $locStr（公网IP ${p.publicIp}），疑似被强关机、断网或清除数据。"
                store.audit("peer_silent", msg, p.memberId, store.deviceName())
                postLocalAlert("防盗失联警告：${p.deviceName.ifBlank { "成员手机" }}", msg)
            }
        }
    }

    private fun checkDoctorAndDrill() {
        val store = FamilyStore.get(this)
        val now = System.currentTimeMillis()
        val lastDoc = store.getSetting("last_doctor_ts", "0").toLongOrNull() ?: 0L
        if (now - lastDoc > 24 * 3600_000L) {
            store.putSetting("last_doctor_ts", now.toString())
            val report = TriggerCoordinator.get(this).runDoctorReport()
            if (report.contains("【异常】")) {
                store.audit("doctor_warn", "每日体检发现异常：$report", store.myMemberId(), store.deviceName())
                postLocalAlert("家庭守护体检异常", report.take(200))
            }
        }
        val lastDrill = store.getSetting("last_drill_ts", "0").toLongOrNull() ?: 0L
        if (now - lastDrill > 7L * 24 * 3600_000L) {
            store.putSetting("last_drill_ts", now.toString())
            svcScope.launch {
                EvidenceHub.get(this@FamilyLinkService).triggerPipeline(applicationContext, "每周防护演练包", "weekly_drill", includeAudioSnippet = false)
            }
        }
    }

    private fun postLocalAlert(title: String, text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel("family_alerts", "家庭防盗告警", NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(this, System.currentTimeMillis().toInt(), notificationIntent(), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            nm.notify(System.currentTimeMillis().toInt(), NotificationCompat.Builder(this, "family_alerts")
                .setSmallIcon(R.drawable.ic_notifications).setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(pi).setAutoCancel(true).build())
        } catch (_: Exception) {}
    }

    object LockWatchdog {
        fun schedule(ctx: Context, delayMs: Long) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = PendingIntent.getForegroundService(
                    ctx, 9911, Intent(ctx, FamilyLinkService::class.java).setAction(ACTION_START),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val triggerAt = System.currentTimeMillis() + delayMs
                // API 31+ 未授予精确闹钟权限时降级 setAndAllowWhileIdle，防 SecurityException 导致完全拉活失效
                val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
                if (canExact) {
                    try { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi) }
                    catch (_: Exception) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi) }
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            } catch (_: Exception) {}
        }
    }
}
