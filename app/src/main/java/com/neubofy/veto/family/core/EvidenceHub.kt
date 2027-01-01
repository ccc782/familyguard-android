package com.neubofy.veto.family.core

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.neubofy.veto.R
import com.neubofy.veto.family.capture.CaptureEngine
import com.neubofy.veto.family.net.PeerBroadcaster
import com.neubofy.veto.family.net.PeerClient
import com.neubofy.veto.family.outbound.OutboundNotifiers
import com.neubofy.veto.family.ui.FamilyActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class EvidenceHub private constructor(private val appContext: Context) {
    val repo = EvidenceRepo(appContext, FamilyStore.get(appContext))
    private val pipelineMutex = Mutex()
    private val lastRunMs = ConcurrentHashMap<String, Long>()

    init {
        repo.setOnNewEvidenceListener { m, notifyLocal ->
            if (notifyLocal && m.sourceMemberId != FamilyStore.get(appContext).myMemberId()) {
                postLocalEvidenceNotification(m)
            }
        }
    }

    private fun postLocalEvidenceNotification(m: EvidenceManifest) {
        try {
            val ctx = appContext
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(android.app.NotificationChannel("family_alerts", "家庭防盗告警", NotificationManager.IMPORTANCE_HIGH))
            val locText = if (m.lat != null && m.lon != null) "%.5f,%.5f (±%.0fm)".format(m.lat, m.lon, m.accuracy ?: 0.0) else "无GPS坐标"
            val title = "【${m.sourceDeviceName}】${reasonLabel(m.reason)}"
            val text = "位置：$locText ｜ 电量 ${m.battery}% ｜ 附件 ${m.media.size} 个"
            val intent = Intent(ctx, FamilyActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = android.app.PendingIntent.getActivity(ctx, m.evidenceId.hashCode(), intent, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(ctx, "family_alerts")
                .setSmallIcon(R.drawable.ic_notifications).setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText("$text\n$locText")).setContentIntent(pi).setAutoCancel(true).build()
            nm.notify(m.evidenceId.hashCode(), n)
        } catch (_: Exception) {}
    }

    fun reasonLabel(r: String): String = when (r) {
        "lock_engage" -> "已触发锁机追踪"
        "lock_engage_fast" -> "锁机即时位置快照"
        "wrong_pin_first" -> "锁屏密码第1次输错"
        "wrong_pin_burst" -> "连续密码错误异常"
        "screen_unlock_try" -> "锁屏解锁尝试（亮屏抓拍）"
        "audio_silenced" -> "录音被静音/关闭"
        "sim_removed" -> "SIM卡被拔出"
        "sim_swapped" -> "检测到换卡"
        "new_network" -> "连入陌生网络/新IP"
        "gps_recovered" -> "出洞恢复定位"
        "remote_photo" -> "远程双摄指令"
        "remote_audio" -> "远程录音指令"
        "remote_locate" -> "远程定位指令"
        "usb_attach" -> "USB连接电脑"
        "admin_disable_try" -> "尝试关闭设备管理员"
        "low_battery" -> "低电量告警"
        "boot_up" -> "重新开机上线"
        "forced_poweroff_prev" -> "上次异常断电/强关"
        "shutdown_now" -> "正在关机最后位置"
        "gps_pdr_move" -> "定位更新"
        else -> r
    }

    fun cacheLastLocation(ctx: Context, f: LocationAndRadio.Fix) {
        appContext.getSharedPreferences("family_dp_loc", Context.MODE_PRIVATE).edit()
            .putString("last_lat", f.lat.toString()).putString("last_lon", f.lon.toString())
            .putString("last_acc", f.accuracy.toString()).putLong("last_ts", f.timeMs).apply()
        // 定位历史写入 SQLCipher 加密库，供找回后核对轨迹（明文 prefs 只保留最后一次）
        runCatching {
            SecureEventStore.recordLocation(appContext, f.lat, f.lon, f.accuracy.toFloat(), "fix")
        }
    }

    fun lastCachedLocationJson(ctx: Context): String? {
        val p = ctx.getSharedPreferences("family_dp_loc", Context.MODE_PRIVATE)
        val lat = p.getString("last_lat", null) ?: return null
        val lon = p.getString("last_lon", null) ?: return null
        val o = JSONObjectLat(lat.toDoubleOrNull() ?: return null, lon.toDoubleOrNull() ?: return null, p.getString("last_acc", "0")?.toDoubleOrNull() ?: 0.0, p.getLong("last_ts", 0L))
        val pubIp = p.getString("public_ip", "") ?: ""
        if (pubIp.isNotBlank()) o.put("publicIp", pubIp)
        return o.toString()
    }

    /**
     * Refresh a lightweight location snapshot (no photo/audio): GPS/NETWORK fix up to 5s, fallback to
     * 30-minute system lastKnownLocation, merged with public IP cache and persisted for lastCachedLocationJson.
     */
    suspend fun refreshLightLocation(ctx: Context): org.json.JSONObject {
        val store = FamilyStore.get(ctx)
        val fix = try { LocationAndRadio.freshLightFix(ctx, 5000L) } catch (_: Exception) { null }
        if (fix != null) {
            try { cacheLastLocation(ctx, fix) } catch (_: Exception) {}
        }
        val pubIp = try {
            withTimeoutOrNull(3000L) { PeerClient.fetchPublicIpConcurrent() }
        } catch (_: Exception) { null }
            .orEmpty()
            .ifBlank { store.getSetting("last_public_ip", "") }
        if (pubIp.isNotBlank()) {
            store.putSetting("last_public_ip", pubIp)
            try {
                appContext.getSharedPreferences("family_dp_loc", Context.MODE_PRIVATE).edit().putString("public_ip", pubIp).apply()
            } catch (_: Exception) {}
        }
        val json = if (fix != null) {
            org.json.JSONObject().put("lat", fix.lat).put("lon", fix.lon).put("accuracy", fix.accuracy)
                .put("provider", fix.provider).put("timeMs", fix.timeMs)
        } else {
            lastCachedLocationJson(ctx)?.let { org.json.JSONObject(it) } ?: org.json.JSONObject()
        }
        if (pubIp.isNotBlank()) json.put("publicIp", pubIp)
        try {
            appContext.getSharedPreferences("family_dp_loc", Context.MODE_PRIVATE).edit()
                .putString("last_cached_json", json.toString()).apply()
        } catch (_: Exception) {}
        return json
    }

    private fun JSONObjectLat(lat: Double, lon: Double, acc: Double, ts: Long): org.json.JSONObject =
        org.json.JSONObject().put("lat", lat).put("lon", lon).put("accuracy", acc).put("timeMs", ts)

    suspend fun quickLocationReport(ctx: Context, reason: String): EvidenceManifest? {
        val store = FamilyStore.get(ctx)
        val f = LocationAndRadio.lastKnownFix(ctx)
        val locJson = if (f != null) {
            cacheLastLocation(ctx, f)
            org.json.JSONObject().put("lat", f.lat).put("lon", f.lon).put("accuracy", f.accuracy).put("provider", f.provider).put("timeMs", f.timeMs)
        } else {
            lastCachedLocationJson(ctx)?.let { org.json.JSONObject(it) } ?: org.json.JSONObject().put("note", "no_location")
        }
        val radio = LocationAndRadio.collectRadioWifiJson(ctx)
        val sim = SimInfoReader.snapshot(ctx)
        val pubIp = PeerClient.fetchPublicIpConcurrent().ifBlank { store.getSetting("last_public_ip", "") }
        if (pubIp.isNotBlank()) store.putSetting("last_public_ip", pubIp)
        val ipJson = org.json.JSONObject().put("publicIp", pubIp).put("ssid", radio.optString("ssid")).put("bssid", radio.optString("bssid"))
            .put("timeSec", System.currentTimeMillis() / 1000L)
        val battery = com.neubofy.veto.utils.Utils.getBatteryLevel(ctx)
        val draft = EvidenceManifest(
            evidenceId = "E_" + com.neubofy.veto.family.crypto.CryptoBox.randomToken(10),
            familyId = store.familyId(), sourceMemberId = store.myMemberId(), sourceDeviceName = store.deviceName(),
            sourcePubB64 = store.pubKey(), reason = reason, ts = System.currentTimeMillis(),
            lat = if (locJson.has("lat")) locJson.optDouble("lat") else null,
            lon = if (locJson.has("lon")) locJson.optDouble("lon") else null,
            accuracy = if (locJson.has("accuracy")) locJson.optDouble("accuracy") else null,
            locationJson = locJson.toString(), ipInfoJson = ipJson.toString(), simInfoJson = sim.json.toString(),
            battery = battery, media = emptyList(), signature = ""
        )
        val (dir, zip) = repo.saveLocalBundle(draft, emptyMap())
        val m = EvidenceManifest.fromJson(org.json.JSONObject(File(dir, "manifest.json").readText()))
        broadcastZip(zip, m)
        return m
    }

    suspend fun triggerPipeline(
        ctx: Context,
        reason: String,
        category: String = reason,
        cooldownSec: Long = 60L,
        force: Boolean = false,
        includeAudioSnippet: Boolean = true,
        taskId: String? = null,
        audioSecs: Long = 12L
    ): String {
        val store = FamilyStore.get(ctx)
        val now = System.currentTimeMillis()
        val last = lastRunMs[category] ?: 0L
        // 被动触发硬保护：远程明确指令(taskId非空)不受限；所有后台自动触发共享最小间隔25s，杜绝多触发源轮番狂拍
        if (taskId == null) {
            val lastAnyPassive = lastRunMs["__global_passive__"] ?: 0L
            if (now - lastAnyPassive < 25_000L) {
                return "已拦截高频被动重复触发（${reason}，距上次取证不足25秒）"
            }
            lastRunMs["__global_passive__"] = now
        }
        if (!force && now - last < cooldownSec * 1000L) {
            return "已合并到节流窗口（${reason}）"
        }
        lastRunMs[category] = now
        var locked = pipelineMutex.tryLock()
        if (!locked && taskId == null) {
            // Passive trigger while another capture is in flight: push lightweight location update now.
            val m = quickLocationReport(ctx, reason)
            return "已并发排队轻量定位回传（证据号 ${m?.evidenceId ?: "-"}）"
        }
        if (!locked) {
            // Explicit remote command (audio/photo/locate): wait for pipeline slot instead of dropping media.
            pipelineMutex.lock()
            locked = true
        }
        try {
            val svc = com.neubofy.veto.family.service.FamilyLinkService.instance
            if (svc != null) {
                // Keep MIC foreground type if a one-shot or loop recording is already in progress,
                // otherwise Android 10+ AppOps would silence it when updating foreground service types.
                val needMicFgs = includeAudioSnippet || CaptureEngine.isRecording()
                try { com.neubofy.veto.family.service.FamilyLinkService.promoteForCapture(svc, needMicFgs) } catch (_: Exception) {}
            }
            val photos = if (svc != null) {
                try { CaptureEngine.captureBothPhotos(svc) } catch (_: Exception) { emptyList() }
            } else emptyList()

            var audioFailReason: String? = null
            val audioSeg: Pair<String, ByteArray>? = if (!includeAudioSnippet) null else {
                val seg: Pair<String, ByteArray>? = if (CaptureEngine.isContinuousRecording()) {
                    // Continuous loop active: attach newest completed valid segment if present, else one-shot record.
                    val dir = File(ctx.filesDir, "audio_ring")
                    val newest = dir.listFiles()
                        ?.filter { !it.name.contains("_once") && CaptureEngine.isRecordingFileValid(it) && now - it.lastModified() < 90_000L }
                        ?.maxByOrNull { it.lastModified() }
                    val fromRing = newest?.let { f -> try { Pair(f.name, f.readBytes()) } catch (_: Exception) { null } }
                    if (fromRing != null && fromRing.second.size > 4096) fromRing
                    else {
                        try { CaptureEngine.recordOnce(ctx, audioSecs) } catch (_: Exception) { null }
                    }
                } else {
                    try { CaptureEngine.recordOnce(ctx, audioSecs) } catch (_: Exception) { null }
                }
                if (seg == null) {
                    audioFailReason = "录音采集重试后仍失败（文件无效/时长不足60%或麦克风被占用）"
                }
                seg
            }

            val fresh = try {
                withContext(Dispatchers.IO) { LocationAndRadio.freshFix(ctx, 7500L, fallbackToLastKnown = false) }
            } catch (_: Exception) { null }
            val lastKnown = try { LocationAndRadio.lastKnownFix(ctx, 30L * 60_000L) } catch (_: Exception) { null }
            val fix = LocationAndRadio.choosePipelineFix(fresh, lastKnown, System.currentTimeMillis())
            val locJson = if (fix != null) {
                cacheLastLocation(ctx, fix)
                org.json.JSONObject().put("lat", fix.lat).put("lon", fix.lon).put("accuracy", fix.accuracy).put("provider", fix.provider).put("timeMs", fix.timeMs)
            } else org.json.JSONObject(lastCachedLocationJson(ctx) ?: "{}")
            val radio = LocationAndRadio.collectRadioWifiJson(ctx)
            locJson.put("radio", radio)
            store.getSetting("last_pdr_note").takeIf { it.isNotBlank() }?.let { locJson.put("pdr", it) }
            val pubIp = PeerClient.fetchPublicIpConcurrent().ifBlank { store.getSetting("last_public_ip", "") }
            if (pubIp.isNotBlank()) store.putSetting("last_public_ip", pubIp)
            val ipJson = org.json.JSONObject().put("publicIp", pubIp).put("timeSec", System.currentTimeMillis() / 1000L)
                .put("ssid", radio.optString("ssid", "")).put("bssid", radio.optString("bssid", ""))
            val sim = SimInfoReader.snapshot(ctx)
            val battery = com.neubofy.veto.utils.Utils.getBatteryLevel(ctx)

            val media = ArrayList<MediaItem>()
            val filesMap = LinkedHashMap<String, Pair<String, ByteArray>>()
            var idx = 1
            photos.forEach { (name, bytes) ->
                val id = "m" + (idx++)
                media.add(MediaItem(id, "photo", name, bytes.size.toLong(), com.neubofy.veto.family.crypto.CryptoBox.sha256Hex(bytes)))
                filesMap[id] = Pair(name, bytes)
            }
            if (audioSeg != null) {
                val id = "m" + (idx++)
                val (n, b) = audioSeg
                media.add(MediaItem(id, "audio", n, b.size.toLong(), com.neubofy.veto.family.crypto.CryptoBox.sha256Hex(b)))
                filesMap[id] = Pair(n, b)
            }

            val draft = EvidenceManifest(
                evidenceId = "E_" + com.neubofy.veto.family.crypto.CryptoBox.randomToken(10),
                familyId = store.familyId(), sourceMemberId = store.myMemberId(), sourceDeviceName = store.deviceName(),
                sourcePubB64 = store.pubKey(), reason = reason, ts = System.currentTimeMillis(),
                lat = if (locJson.has("lat")) locJson.optDouble("lat").takeIf { it.isFinite() } else null,
                lon = if (locJson.has("lon")) locJson.optDouble("lon").takeIf { it.isFinite() } else null,
                accuracy = if (locJson.has("accuracy")) locJson.optDouble("accuracy").takeIf { it.isFinite() } else null,
                locationJson = locJson.toString(), ipInfoJson = ipJson.toString(), simInfoJson = sim.json.toString(),
                battery = battery, media = media, signature = ""
            )
            val (savedDir, zip) = repo.saveLocalBundle(draft, filesMap)
            val finalManifest = draft.let { d -> org.json.JSONObject(savedDir.resolve("manifest.json").readText()) .let { EvidenceManifest.fromJson(it) } }

            if (includeAudioSnippet && audioSeg == null) {
                val why = audioFailReason ?: "录音未生成有效文件"
                try { store.audit("audio_capture_fail", "取证包($reason)缺少音频：$why", store.myMemberId(), store.deviceName()) } catch (_: Exception) {}
                if (taskId != null) TaskRegistry.addResult(taskId, "message", "录音采集失败：$why")
            }

            if (taskId != null) {
                TaskRegistry.addResult(taskId, "message", "智能取证完成：$reason，共 ${media.size} 个媒体文件")
                locJson.let { TaskRegistry.addResult(taskId, "location", it.toString()) }
                for (mi in media) {
                    val f = File(savedDir, mi.mediaId + "__" + EvidenceZipCodec.sanitizeName(mi.fileName))
                    if (f.exists()) TaskRegistry.registerMedia(taskId, mi.mediaId, mi.kind, f.absolutePath)
                }
            }

            broadcastZip(zip, finalManifest)

            // Outbound email & custom server & webhook
            val summaryText = buildString {
                appendLine("事件：${reasonLabel(reason)}（来源：${store.deviceName()}）")
                if (finalManifest.lat != null && finalManifest.lon != null) {
                    appendLine("坐标：%.6f, %.6f（精度 ±%.0f米）".format(finalManifest.lat, finalManifest.lon, finalManifest.accuracy ?: 0.0))
                    appendLine("高德地图：${GeoUtils.amapLink(finalManifest.lat, finalManifest.lon, store.deviceName())}")
                }
                appendLine("公网IP：${ipJson.optString("publicIp")}  时间：${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())}")
                appendLine("电量：${battery}%  Wi-Fi：${radio.optString("ssid")}  SIM：${sim.summary}")
            }
            val emailFiles = ArrayList<File>()
            for (mi in media.take(2)) {
                val f = File(savedDir, mi.mediaId + "__" + EvidenceZipCodec.sanitizeName(mi.fileName))
                if (f.exists()) emailFiles.add(f)
            }
            val forceMail = reason in listOf("lock_engage", "sim_swapped", "sim_removed", "shutdown_now", "forced_poweroff_prev", "wrong_pin_burst", "boot_up")
            OutboundNotifiers.sendEvidenceEmail(ctx, store, "${reasonLabel(reason)} - ${store.deviceName()}", summaryText, emailFiles, "ev_$category", force = forceMail)
            OutboundNotifiers.uploadEncryptedBundleToServer(store, zip, summaryText)
            if (reason in listOf("lock_engage", "sim_swapped", "wrong_pin_burst", "shutdown_now", "forced_poweroff_prev", "low_battery", "audio_silenced")) {
                OutboundNotifiers.sendWebhook(store, "家庭防盗告警：${reasonLabel(reason)}", summaryText, "wh_$category", force = forceMail)
            }
            store.audit("evidence", "生成取证包 ${finalManifest.evidenceId}（${media.size} 文件）原因：${reasonLabel(reason)}", store.myMemberId(), store.deviceName())
            return "已生成取证包并广播全家（${media.size} 个文件，ID ${finalManifest.evidenceId}）"
        } finally {
            try {
                val s = com.neubofy.veto.family.service.FamilyLinkService.instance
                if (s != null) {
                    if (CaptureEngine.isContinuousRecording() || CaptureEngine.isRecording()) {
                        com.neubofy.veto.family.service.FamilyLinkService.promoteForCapture(s, CaptureEngine.isContinuousRecording())
                    } else {
                        com.neubofy.veto.family.service.FamilyLinkService.restoreBaseForeground(s)
                    }
                }
            } catch (_: Exception) {}
            pipelineMutex.unlock()
        }
    }

    fun broadcastZip(zip: ByteArray, manifest: EvidenceManifest) {
        CoroutineScope(Dispatchers.IO).launch {
            PeerBroadcaster.pushZipToPeers(FamilyStore.get(appContext), zip, manifest.sourceMemberId)
        }
    }

    companion object {
        @Volatile private var inst: EvidenceHub? = null
        fun get(ctx: Context): EvidenceHub =
            inst ?: synchronized(this) { inst ?: EvidenceHub(ctx.applicationContext).also { inst = it } }
    }
}
