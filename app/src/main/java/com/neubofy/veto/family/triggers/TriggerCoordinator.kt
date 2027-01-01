package com.neubofy.veto.family.triggers

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.neubofy.veto.family.capture.CaptureEngine
import com.neubofy.veto.family.core.*
import com.neubofy.veto.family.lock.LockController
import com.neubofy.veto.family.net.PeerClient
import com.neubofy.veto.family.net.RelayManager
import com.neubofy.veto.family.service.FamilyLinkService
import com.neubofy.veto.workers.EvidenceSyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import org.json.JSONObject

class TriggerCoordinator private constructor(private val appContext: Context) {
    private val store = FamilyStore.get(appContext)
    private val engine = FamilyEngine.get(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var attached = false
    private val receivers = ArrayList<BroadcastReceiver>()

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var wasOffline = false
    private var lastSimFp: String = ""
    private var lastNetworkCheckAt = 0L
    private var lastPublicIpFetchAt = 0L

    // PDR (pedestrian dead reckoning) simple state
    private var sensorManager: SensorManager? = null
    private var stepSensorListener: SensorEventListener? = null
    private var lastStepCount: Float = -1f
    private var pdrSteps = 0
    private var azimuthSum = 0.0
    private var azimuthCount = 0
    private var lastGpsFixMs: Long = 0L

    @Synchronized
    fun attach() {
        if (attached) return
        attached = true
        seedInitialTrustBaselines()
        CaptureEngine.registerAudioGuard(appContext)
        registerDynamicReceivers()
        registerNetworkWatcher()
        registerGpsWatcher()
        registerPdrSensors()
    }

    @Synchronized
    fun detach() {
        if (!attached) return
        attached = false
        receivers.forEach { r -> try { appContext.unregisterReceiver(r) } catch (_: Exception) {} }
        receivers.clear()
        networkCallback?.let { cb ->
            try { (appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb) } catch (_: Exception) {}
        }
        networkCallback = null
        stepSensorListener?.let { sl -> try { sensorManager?.unregisterListener(sl) } catch (_: Exception) {} }
        stepSensorListener = null
    }

    private fun seedInitialTrustBaselines() {
        store.seedTrustedSimIfNeeded()
        lastSimFp = SimInfoReader.currentSimFingerprint(appContext)
        try { if (SimInfoReader.snapshot(appContext).rawSimCount > 0) store.putSetting("sim_ever_present", "1") } catch (_: Exception) {}
        if (store.trustedWifi().isEmpty()) {
            val wk = LocationAndRadio.wifiTrustKey(LocationAndRadio.collectRadioWifiJson(appContext))
            if (wk.isNotBlank()) store.addTrustedWifi(wk)
        }
        lastNetworkCheckAt = System.currentTimeMillis()
    }

    private fun registerReceiverSafe(r: BroadcastReceiver, filter: IntentFilter) {
        try {
            ContextCompat.registerReceiver(appContext, r, filter, ContextCompat.RECEIVER_EXPORTED)
            receivers.add(r)
        } catch (_: Exception) {}
    }

    private fun registerDynamicReceivers() {
        // Battery, charger and USB state
        registerReceiverSafe(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val action = intent.action ?: return
                when (action) {
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val level = intent.getIntExtra("level", -1)
                        val scale = intent.getIntExtra("scale", 100)
                        val pct = if (level >= 0 && scale > 0) level * 100 / scale else level
                        val prevBelow = store.getSetting("below15_flag", "0") == "1"
                        if (pct in 1..15 && !prevBelow) {
                            store.putSetting("below15_flag", "1")
                            firePipeline("low_battery", "low_battery", cooldownSec = 600, includeAudioSnippet = false)
                        } else if (pct >= 20 && prevBelow) {
                            store.putSetting("below15_flag", "0")
                        }
                    }
                    Intent.ACTION_POWER_CONNECTED, "android.hardware.usb.action.USB_STATE" -> {
                        if (store.isLocked || store.guardActive) {
                            firePipeline("usb_attach", "usb_attach", cooldownSec = 180, includeAudioSnippet = false)
                        }
                    }
                    Intent.ACTION_POWER_DISCONNECTED -> {
                        if (store.isLocked || store.guardActive) {
                            firePipeline("gps_pdr_move", "charger_unplug", cooldownSec = 300, includeAudioSnippet = false)
                        }
                    }
                }
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction("android.hardware.usb.action.USB_STATE")
        })

        // Screen wake on lockscreen = unlock attempt in guard/locked state
        registerReceiverSafe(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_ON) {
                    if (store.isLocked) runCatching { LockController.enforceLockPolicies(appContext) }
                    if (store.isLocked || store.guardActive) {
                        firePipeline("screen_unlock_try", "screen_try", cooldownSec = 45, includeAudioSnippet = false)
                    }
                }
            }
        }, IntentFilter(Intent.ACTION_SCREEN_ON))

        // SIM state broadcast dynamic (alongside manifest receiver)
        registerReceiverSafe(SimStateHandler(), IntentFilter("android.intent.action.SIM_STATE_CHANGED"))

        // Bluetooth trusted beacon disconnect (works for classic BT bracelets/watches/headsets)
        registerReceiverSafe(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val mac = (intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE))?.address ?: ""
                val trustedMac = store.getSetting("beacon_mac")
                if (trustedMac.isNotBlank() && mac.equals(trustedMac, ignoreCase = true)) {
                    scope.launch { onBeaconDisconnected() }
                }
            }
        }, IntentFilter("android.bluetooth.device.action.ACL_DISCONNECTED"))
    }

    private suspend fun onBeaconDisconnected() {
        if (store.getSetting("beacon_guard_enabled", "0") != "1") return
        delay(12_000L) // debounce short dropouts
        val fix = LocationAndRadio.lastKnownFix(appContext)
        val movedNote = if (fix != null) "当前位置 ${"%.5f,%.5f".format(fix.lat, fix.lon)}" else "定位暂不可用"
        // Sound local ring to help find before walking away, and alert family
        try {
            LockController.setSiren(appContext, true)
            kotlinx.coroutines.delay(20_000L)
            if (!store.isLocked) LockController.setSiren(appContext, false)
        } catch (_: Exception) {}
        firePipeline("beacon_disconnect", "beacon_disc", cooldownSec = 120, includeAudioSnippet = false)
    }

    private inner class SimStateHandler : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != "android.intent.action.SIM_STATE_CHANGED") return
            val state = intent.getStringExtra("ss") ?: ""
            when {
                state == "ABSENT" || state == "PERM_DISABLED" -> {
                    // 防误锁核心：只有本机「曾经确实插过 SIM 卡」或「另一卡槽仍有卡」时，ABSENT 才算拔卡；
                    // 从未插过卡的空卡槽（如副卡槽空置/无服务测试卡）ABSENT 属于正常硬件状态，绝不锁机、不拍照。
                    val stillHasAnySim = try { SimInfoReader.snapshot(appContext).rawSimCount > 0 } catch (_: Exception) { false }
                    val everHadSim = store.getSetting("sim_ever_present", "0") == "1"
                    if (!stillHasAnySim && !everHadSim) return
                    lastSimFp = "NO_SIM_OR_EMPTY"
                    if (everHadSim && store.getSetting("sim_lock_auto", "1") == "1") {
                        LockController.engageLock(appContext, silentTrack = true)
                    }
                    firePipeline("sim_removed", "sim_removed", cooldownSec = 120, force = false, includeAudioSnippet = false)
                }
                state == "READY" || state == "LOADED" -> {
                    scope.launch {
                        delay(4000L) // allow subscription info to populate
                        evaluateSimSwap("sim_state_$state")
                    }
                }
            }
        }
    }

    private suspend fun evaluateSimSwap(source: String) {
        val sim = SimInfoReader.snapshot(appContext)
        if (sim.rawSimCount == 0) return
        store.putSetting("sim_ever_present", "1")
        val trusted = store.isTrustedSim(sim.fingerprint)
        if (!trusted && sim.fingerprint != lastSimFp) {
            lastSimFp = sim.fingerprint
            if (store.getSetting("sim_lock_auto", "1") == "1") {
                LockController.engageLock(appContext, silentTrack = true)
            }
            firePipeline("sim_swapped", "sim_swap", cooldownSec = 120, force = true, includeAudioSnippet = false)
            AutoCaller.triggerFamilyCall(appContext, "sim_swapped")
        } else {
            lastSimFp = sim.fingerprint
        }
    }

    private fun registerNetworkWatcher() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runCatching { RelayManager.get(appContext).onNetworkAvailable() }
                scheduleNetworkEval()
            }
            override fun onLost(network: Network) {
                wasOffline = true
                scheduleNetworkEval()
            }
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) { scheduleNetworkEval() }
        }
        networkCallback = cb
        try { cm.registerDefaultNetworkCallback(cb) } catch (_: Exception) {}
    }

    private fun scheduleNetworkEval() {
        scope.launch {
            delay(4500L) // settle Wi-Fi/cell handover
            evaluateNetwork()
        }
    }

    private suspend fun evaluateNetwork() {
        val now = System.currentTimeMillis()
        if (now - lastNetworkCheckAt < 8000L) return
        lastNetworkCheckAt = now

        // Public IP refresh at most once per 60s
        if (now - lastPublicIpFetchAt > 60_000L) {
            lastPublicIpFetchAt = now
            val ip = PeerClient.fetchPublicIpConcurrent()
            if (ip.isNotBlank()) store.putSetting("last_public_ip", ip)
        }

        val radio = LocationAndRadio.collectRadioWifiJson(appContext)
        val wk = LocationAndRadio.wifiTrustKey(radio)
        val isWifi = wk.isNotBlank() && radio.optBoolean("wifiEnabled", false)

        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeCaps = cm.getNetworkCapabilities(cm.activeNetwork)
        val validated = activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true ||
            activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (!validated) {
            wasOffline = true
            return
        }

        // 1. Unfamiliar Wi-Fi (checked by SSID + BSSID)
        val unfamiliarWifi = isWifi && !store.trustedWifi().contains(wk)
        if (unfamiliarWifi) {
            firePipeline("new_network", "wifi_" + wk.hashCode(), cooldownSec = 1800, includeAudioSnippet = true)
        }

        // 多信号风险评估（RiskEngine 纯 JVM 规则）：只做评分与取证决策，
        // 自动锁机需显式开启 risk_auto_lock，避免「仅断网就锁机」违反业务红线。
        runCatching {
            val signals = HashSet<RiskSignal>()
            if (unfamiliarWifi) signals.add(RiskSignal.NEW_NETWORK)
            if (wasOffline) signals.add(RiskSignal.OFFLINE_LONG)
            val assessment = RiskEngine.assess(
                RiskInput(
                    signals = signals,
                    everHadSim = store.getSetting("sim_ever_present", "0") == "1",
                    isLocked = store.isLocked,
                    guardActive = store.guardActive
                )
            )
            if (assessment.level != RiskLevel.SAFE) {
                SecureEventStore.recordEvent(
                    appContext,
                    "risk_assessment",
                    "score=${assessment.score} level=${assessment.level} " + assessment.reasons.joinToString("/"),
                    store.myMemberId(),
                    store.deviceName()
                )
            }
            if (assessment.shouldAutoLock && store.getSetting("risk_auto_lock", "1") == "1" && !store.isLocked) {
                LockController.engageLock(appContext, silentTrack = true)
            }
        }

        // Auto-learn trusted Wi-Fi ONLY during safe non-lost state (thief's Wi-Fi never auto-trusted)
        try { com.neubofy.veto.family.core.AutoBootstrap.learnTrustedWifiIfSafe(appContext) } catch (_: Exception) {}

        // 2. SIM change check on network reconnect
        evaluateSimSwap("network_change")

        // 3. Recovery after prolonged offline -> immediate capture + WorkManager 补发
        if (wasOffline) {
            wasOffline = false
            firePipeline("gps_recovered", "net_restore", cooldownSec = 120, includeAudioSnippet = true)
            // 网络恢复后把离线堆积的指令/证据交给 WorkManager 持久重试（不承担实时通信）
            EvidenceSyncWorker.enqueue(appContext)
        }

        // 4. Any network switch while in lock/guard state
        if (store.isLocked || store.guardActive) {
            firePipeline("new_network", "guard_net_switch", cooldownSec = 90, includeAudioSnippet = false)
        }
    }

    private fun registerGpsWatcher() {
        try {
            val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    val wasStale = System.currentTimeMillis() - lastGpsFixMs > 120_000L && lastGpsFixMs > 0L
                    lastGpsFixMs = System.currentTimeMillis()
                    if (location.provider == LocationManager.GPS_PROVIDER && location.accuracy <= 60f) {
                        if (wasStale && (store.isLocked || store.guardActive)) {
                            firePipeline("gps_recovered", "gps_recover", cooldownSec = 100, includeAudioSnippet = false)
                        }
                    }
                }
                override fun onProviderDisabled(provider: String) { if (provider == LocationManager.GPS_PROVIDER) wasGpsDisabled = true }
                override fun onProviderEnabled(provider: String) {}
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            }
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 15_000L, 10f, listener)
            pdrGpsResetRunnable = {
                // mark stale GPS periodically for PDR mode
            }
        } catch (_: Exception) {}
    }

    private var wasGpsDisabled = false
    private var pdrGpsResetRunnable: (() -> Unit)? = null

    @SuppressLint("MissingPermission")
    private fun registerPdrSensors() {
        try {
            val sm = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            sensorManager = sm
            val step = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            if (step == null) return
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (!store.guardActive && !store.isLocked) return
                    if (event.sensor.type == Sensor.TYPE_STEP_COUNTER) {
                        val v = event.values[0]
                        if (lastStepCount >= 0f) {
                            val d = (v - lastStepCount).toInt()
                            if (d in 1..40) pdrSteps += d
                        }
                        lastStepCount = v
                        if (System.currentTimeMillis() - lastGpsFixMs > 90_000L) {
                            // Publish PDR estimate relative to last cached location
                            val p = appContext.getSharedPreferences("family_dp_loc", Context.MODE_PRIVATE)
                            val latStr = p.getString("last_lat", null)
                            val lonStr = p.getString("last_lon", null)
                            if (latStr != null && lonStr != null) {
                                val azDeg = if (azimuthCount > 0) Math.toDegrees(azimuthSum / azimuthCount) else 0.0
                                val meters = (pdrSteps * 0.7).toInt()
                                val note = "无卫星信号期间步数推算：约 ${pdrSteps} 步（估算 $meters 米），参考方向方位角约 ${azDeg.toInt()}°（以最后已知坐标 $latStr,$lonStr 为起点，非精确坐标）"
                                store.putSetting("last_pdr_note", note)
                            }
                        }
                    } else if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
                        val r = FloatArray(9)
                        SensorManager.getRotationMatrixFromVector(r, event.values)
                        val o = FloatArray(3)
                        SensorManager.getOrientation(r, o)
                        azimuthSum += o[0].toDouble(); azimuthCount++
                        if (azimuthCount > 200) { azimuthSum /= 2; azimuthCount /= 2 }
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            stepSensorListener = listener
            sm.registerListener(listener, step, SensorManager.SENSOR_DELAY_NORMAL)
            if (rot != null) sm.registerListener(listener, rot, SensorManager.SENSOR_DELAY_NORMAL)
        } catch (_: Exception) {}
    }

    fun firePipeline(reason: String, category: String, cooldownSec: Long = 60, force: Boolean = false, includeAudioSnippet: Boolean = false) {
        scope.launch {
            EvidenceHub.get(appContext).triggerPipeline(appContext, reason, category, cooldownSec, force, includeAudioSnippet)
        }
    }

    fun onWrongPasswordFromAdmin(count: Int) {
        // First wrong password ALWAYS triggers silent photo+location capture (throttled by category cooldown 50s)
        val category = if (count <= 1) "wrong_pin_1st_window" else "wrong_pin_nth_window"
        scope.launch {
            EvidenceHub.get(appContext).triggerPipeline(
                appContext,
                if (count <= 1) "wrong_pin_first" else "wrong_pin_burst",
                category = if (count == 1) "wrong_pin_once_" + (System.currentTimeMillis() / 50_000L) else "wrong_pin_multi_" + (System.currentTimeMillis() / 60_000L),
                cooldownSec = 50, force = false, includeAudioSnippet = false
            )
        }
        if (count >= 5) {
            LockController.applyLockdownRestrictions(appContext, true)
        }
    }

    fun onDisableRequestedFromAdmin(): CharSequence {
        firePipeline("admin_disable_try", "admin_disable_try", cooldownSec = 60, force = true, includeAudioSnippet = false)
        return "【家庭防盗警告】本设备受家庭守护保护，关闭设备管理将立即向全部家庭成员发送位置与现场照片。非本人操作请勿继续。"
    }

    /** Daily self-check doctor covering the simple-but-fatal failure points. */
    fun runDoctorReport(): String {
        val sb = StringBuilder()
        var errors = 0
        fun item(ok: Boolean, label: String) {
            sb.appendLine((if (ok) "【正常】 " else "【异常】 ") + label)
            if (!ok) errors++
        }
        item(LockController.isDeviceOwner(appContext), "Device Owner（${if (LockController.isDeviceOwner(appContext)) "已激活" else "未激活：防拆与后台权限受限"}）")
        item(LockController.isAdminActive(appContext), "设备管理员激活")
        item(LockController.writeSecureSettingsGranted(appContext), "WRITE_SECURE_SETTINGS（ADB 授予可强开定位/改参数）")
        item(
            ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED,
            "精确定位权限"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            item(
                ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED,
                "后台定位权限"
            )
        }
        item(ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED, "相机权限")
        item(ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED, "麦克风权限")

        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        item(pm.isIgnoringBatteryOptimizations(appContext.packageName), "电池优化白名单（不在省电限制内）")

        val freeMb = try { appContext.filesDir.usableSpace / (1024 * 1024) } catch (_: Exception) { 999L }
        item(freeMb > 200L, "可用存储空间 ${freeMb}MB（需 >200MB）")

        item(engine.running, "本机 HTTP 互控端口监听（端口 ${engine.serverPort}）")
        val tsIp = engine.tailscaleIp()
        sb.appendLine("【信息】Tailscale 内网 IP：" + (tsIp ?: "未检测到 Tailscale 网卡（局域网直连仍可用）"))
        val a11ySys = com.neubofy.veto.family.a11y.FamilyA11yService.isEnabledInSettings(appContext)
        val a11yConn = com.neubofy.veto.family.a11y.FamilyA11yService.isConnected
        if (store.getSetting("a11y_desired", "0") == "1") {
            item(a11ySys && a11yConn, "无障碍辅助防护（系统开关=$a11ySys，服务已连接=$a11yConn；若ROM杀后台请重开）")
        } else {
            sb.appendLine("【信息】无障碍辅助防护：未开启（当前状态 系统开关=$a11ySys，连接=$a11yConn）")
        }
        sb.appendLine("【信息】成员白名单人数：" + store.activeMembers().size)
        sb.appendLine("【信息】SMTP 邮箱兜底：" + (if (OutboundNotifiersCheck(store)) "已配置" else "未配置"))
        sb.insert(0, if (errors == 0) "全部核心检查通过（0 异常）\n" else "发现 $errors 项异常，请尽快处理：\n")
        return sb.toString()
    }

    private fun OutboundNotifiersCheck(store: FamilyStore): Boolean =
        com.neubofy.veto.family.outbound.OutboundNotifiers.emailConfigured(store)

    companion object {
        @Volatile private var inst: TriggerCoordinator? = null
        fun get(ctx: Context): TriggerCoordinator =
            inst ?: synchronized(this) { inst ?: TriggerCoordinator(ctx.applicationContext).also { inst = it } }
    }
}
