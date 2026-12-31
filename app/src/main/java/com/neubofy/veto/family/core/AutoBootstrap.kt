package com.neubofy.veto.family.core

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.neubofy.veto.family.a11y.FamilyA11yService
import com.neubofy.veto.family.lock.LockController
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic install / first-process bootstrap and self-verification.
 * Everything lives inside the single APK: no PC or server is required for these checks.
 */
object AutoBootstrap {

    private val running = AtomicBoolean(false)

    fun runAsync(ctx: Context, onDone: ((String) -> Unit)? = null) {
        if (!running.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        Thread {
            val summary = try {
                runSync(app)
            } catch (e: Exception) {
                "自检异常：" + (e.message ?: e.javaClass.simpleName)
            } finally {
                running.set(false)
            }
            if (onDone != null) {
                Handler(Looper.getMainLooper()).post { onDone.invoke(summary) }
            }
        }.start()
    }

    fun runSync(app: Context): String {
        val um = app.getSystemService(android.content.Context.USER_SERVICE) as android.os.UserManager
        if (um != null && !um.isUserUnlocked) {
            return "机主尚未首次解锁，已执行未解锁期锁机保护；解锁后将自动完成全量自检"
        }
        val store = FamilyStore.get(app)
        // 清理底座 Veto 原生防盗引擎的独立开关与残留状态，避免双引擎抢屏幕/响铃/弹窗干扰正常使用
        try {
            val sr = com.neubofy.veto.data.SettingsRepository.getInstance(app)
            sr.set(com.neubofy.veto.data.Settings.SET_THEFT_WRONG_PASS_ENABLED, false)
            if (!store.isLocked) {
                sr.set(com.neubofy.veto.data.Settings.SET_THEFT_MODE_ACTIVE, false)
                sr.set(com.neubofy.veto.data.Settings.SET_THEFT_MODE_CONFIRMED, false)
                try { app.stopService(android.content.Intent(app, com.neubofy.veto.services.TheftModeService::class.java)) } catch (_: Exception) {}
                try { com.neubofy.veto.services.RingerService.stopRinging(app) } catch (_: Exception) {}
                try { androidx.work.WorkManager.getInstance(app).cancelUniqueWork("veto_theft_locate_worker") } catch (_: Exception) {}
                try { (app.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).cancel(701) } catch (_: Exception) {}
                try { app.sendBroadcast(android.content.Intent("com.neubofy.veto.ACTION_FINISH_LOCK_SCREEN").setPackage(app.packageName)) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        store.mirrorLockSettingsToDp()
        // 1. Start local HTTP mutual-control endpoint and trigger engines
        runCatching { FamilyEngine.get(app).start() }
        runCatching { store.seedTrustedSimIfNeeded() }

        // 2. Learn trusted Wi-Fi only during safe normal usage
        val wifiLearned = learnTrustedWifiIfSafe(app)

        // 3. Apply baseline anti-tamper + passive Device Owner hardening automatically when DO present
        runCatching { LockController.applyBaseAntiTamper(app) }
        if (store.getSetting("auto_location_on", "1") == "1") {
            runCatching { LockController.ensureLocationSwitchOn(app) }
        }
        var doAppliedCount = 0
        if (LockController.isDeviceOwner(app)) {
            doAppliedCount++
            val d = LockController.dpm(app)
            val admin = android.content.ComponentName(app, com.neubofy.veto.receiver.DeviceAdminReceiver::class.java)
            // 不强制修改用户的系统自动锁屏时间（避免日常使用其他 App 被强制 60s 锁屏）
            val phones = store.getSetting("contact_phones", "").trim()
            if (phones.isNotBlank()) {
                runCatching { d.setDeviceOwnerLockScreenInfo(admin, "拾到请联系家属：$phones") }
            }
        }

        // 4. Accessibility self-enable when WRITE_SECURE_SETTINGS is granted (via ADB script)
        if (!FamilyA11yService.isEnabledInSettings(app)) {
            if (FamilyA11yService.trySelfEnableViaSecureSettings(app)) {
                store.putSetting("a11y_desired", "1")
            }
        } else {
            store.putSetting("a11y_desired", "1")
        }

        // 5. Full self-verification summary (pure checks, no heavy capture)
        val checks = selfCheckItems(app)
        val passCount = checks.count { it.second }
        val failItems = checks.filter { !it.second }.map { it.first }
        val report = if (failItems.isEmpty()) {
            "全部 $passCount 项核心自检通过，后台自动守护运行中"
        } else {
            "自检通过 $passCount/${checks.size} 项，待处理：${failItems.joinToString("、")}" + (if (wifiLearned) "（已自动学习当前信任Wi-Fi）" else "")
        }
        store.putSetting("selfcheck_summary", report)
        store.putSetting("selfcheck_ts", System.currentTimeMillis().toString())
        return report
    }

    fun selfCheckItems(app: Context): List<Pair<String, Boolean>> {
        val store = FamilyStore.get(app)
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        fun granted(p: String) = ContextCompat.checkSelfPermission(app, p) == PackageManager.PERMISSION_GRANTED
        val corePerms = granted(android.Manifest.permission.CAMERA) &&
            granted(android.Manifest.permission.RECORD_AUDIO) &&
            granted(android.Manifest.permission.ACCESS_FINE_LOCATION)
        val items = ArrayList<Pair<String, Boolean>>()
        items.add("核心权限(相机/麦克风/定位)" to corePerms)
        items.add("电池优化白名单" to pm.isIgnoringBatteryOptimizations(app.packageName))
        items.add("本机互控服务" to FamilyEngine.get(app).running)
        items.add("家庭口令已设置" to (store.passMeta().third > 0L))
        items.add("已加入家庭" to store.isInFamily())
        if (LockController.isDeviceOwner(app)) {
            items.add("Device Owner 防拆" to LockController.isAdminActive(app))
        } else {
            items.add("Device Owner（可选，连电脑一键激活）" to false)
        }
        return items
    }

    @android.annotation.SuppressLint("MissingPermission")
    fun learnTrustedWifiIfSafe(app: Context): Boolean {
        val store = FamilyStore.get(app)
        if (!PolicyRules.shouldLearnTrustedWifi(store.isLocked, store.guardActive)) return false
        val pair = currentWifiSsidAndBssid(app) ?: return false
        if (pair.first.isBlank() || pair.second.isBlank() || pair.first == "<unknown ssid>") return false
        store.addTrustedWifi(pair.first + "|" + pair.second.uppercase())
        return true
    }

    @android.annotation.SuppressLint("MissingPermission")
    fun currentWifiSsidAndBssid(app: Context): Pair<String, String>? {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val net = cm.activeNetwork ?: return fallbackLegacyWifi(app)
                val caps = cm.getNetworkCapabilities(net) ?: return fallbackLegacyWifi(app)
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
                val ti = caps.transportInfo
                if (ti is WifiInfo) {
                    val ssid = ti.ssid?.removePrefix("\"")?.removeSuffix("\"") ?: ""
                    val bssid = ti.bssid ?: ""
                    return Pair(ssid, bssid)
                }
            }
            return fallbackLegacyWifi(app)
        } catch (_: Exception) {
            return fallbackLegacyWifi(app)
        }
    }

    @Suppress("DEPRECATION")
    private fun fallbackLegacyWifi(app: Context): Pair<String, String>? {
        return try {
            val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (!wm.isWifiEnabled) return null
            val wi = wm.connectionInfo ?: return null
            val ssid = wi.ssid?.removePrefix("\"")?.removeSuffix("\"") ?: ""
            Pair(ssid, wi.bssid ?: "")
        } catch (_: Exception) { null }
    }
}
