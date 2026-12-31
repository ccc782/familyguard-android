package com.neubofy.veto.family.track

import android.content.Context
import com.neubofy.veto.family.core.EvidenceHub
import com.neubofy.veto.family.core.FamilyEngine
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.core.LocationAndRadio
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlin.math.roundToInt

/** 纯 JVM 参数边界与调度规则（不引用任何 Android 类，供单元测试直接验证）。 */
object StealthTrackRules {
    const val MIN_INTERVAL_SEC = 20
    const val MAX_INTERVAL_SEC = 1800
    const val DEFAULT_INTERVAL_SEC = 30

    const val MIN_DURATION_MIN = 5
    const val MAX_DURATION_MIN = 12 * 60
    const val DEFAULT_DURATION_MIN = 60

    fun normalizeIntervalSec(raw: Int?): Int =
        (raw ?: DEFAULT_INTERVAL_SEC).coerceIn(MIN_INTERVAL_SEC, MAX_INTERVAL_SEC)

    fun parseIntervalSec(params: Map<String, String>): Int =
        normalizeIntervalSec(params["intervalSec"]?.trim()?.toIntOrNull())

    fun normalizeDurationMin(raw: Int?): Int =
        (raw ?: DEFAULT_DURATION_MIN).coerceIn(MIN_DURATION_MIN, MAX_DURATION_MIN)

    fun parseDurationMin(params: Map<String, String>): Int =
        normalizeDurationMin(params["durationMin"]?.trim()?.toIntOrNull())

    fun parseWithPhoto(params: Map<String, String>): Boolean = params["withPhoto"] == "1"

    /**
     * 返回两次拍照间隔秒数；0 表示不拍照。
     * withPhoto=false 恒为 0；photoEverySec 未指定时默认等于 intervalSec；显式 "0"/负数表示纯位置不拍照。
     */
    fun normalizePhotoEverySec(intervalSec: Int, withPhoto: Boolean, photoEverySec: Long?): Long {
        if (!withPhoto) return 0L
        if (photoEverySec == null) return intervalSec.toLong()
        if (photoEverySec <= 0L) return 0L
        return photoEverySec.coerceAtMost(MAX_INTERVAL_SEC.toLong())
    }

    fun parsePhotoEverySec(params: Map<String, String>, intervalSec: Int, withPhoto: Boolean): Long {
        val rawStr = params["photoEverySec"]?.trim()
        val raw = if (rawStr.isNullOrEmpty()) null else rawStr.toLongOrNull()
        return normalizePhotoEverySec(intervalSec, withPhoto, raw)
    }

    fun computeUntilMs(nowMs: Long, durationMin: Int): Long =
        nowMs + normalizeDurationMin(durationMin) * 60_000L

    /** untilMs<=0 视为无效/已结束；nowMs 到达截止时刻即算到期。 */
    fun isTrackExpired(untilMs: Long, nowMs: Long): Boolean =
        untilMs <= 0L || nowMs >= untilMs

    fun shouldTakePhoto(withPhoto: Boolean, photoEverySec: Long, lastPhotoMs: Long, nowMs: Long): Boolean {
        if (!withPhoto || photoEverySec <= 0L) return false
        if (lastPhotoMs <= 0L) return true
        return nowMs - lastPhotoMs >= photoEverySec * 1000L
    }

    fun isValidLatLon(lat: Double, lon: Double): Boolean =
        lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)
}

/**
 * 间谍级持续静默追踪：只回传位置（可选低频拍照），绝不出声、绝不弹界面、绝不常驻开麦。
 * 状态持久化在 FamilyStore settings 中，引擎/进程重启后可自动恢复未到期任务。
 */
object StealthTrackManager {
    private const val KEY_ACTIVE = "stealth_track_active"
    private const val KEY_INTERVAL = "stealth_track_interval_sec"
    private const val KEY_UNTIL = "stealth_track_until_ms"
    private const val KEY_WITH_PHOTO = "stealth_track_with_photo"
    private const val KEY_PHOTO_EVERY = "stealth_track_photo_every_sec"
    private const val KEY_LAST_PHOTO = "stealth_track_last_photo_ms"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile private var trackJob: Job? = null

    /** 目标机本地执行 track_start（runAction 已处于协程环境）。 */
    fun startTrackingLocal(ctx: Context, params: Map<String, String>): String {
        val appCtx = ctx.applicationContext
        val store = FamilyStore.get(appCtx)
        val interval = StealthTrackRules.parseIntervalSec(params)
        val duration = StealthTrackRules.parseDurationMin(params)
        val withPhoto = StealthTrackRules.parseWithPhoto(params)
        val photoEvery = StealthTrackRules.parsePhotoEverySec(params, interval, withPhoto)
        val now = System.currentTimeMillis()
        val until = StealthTrackRules.computeUntilMs(now, duration)

        store.putSetting(KEY_INTERVAL, interval.toString())
        store.putSetting(KEY_UNTIL, until.toString())
        store.putSetting(KEY_WITH_PHOTO, if (withPhoto) "1" else "0")
        store.putSetting(KEY_PHOTO_EVERY, photoEvery.toString())
        store.putSetting(KEY_LAST_PHOTO, "0")
        store.putSetting(KEY_ACTIVE, "1")

        launchLoop(appCtx)
        val photoDesc = if (photoEvery > 0L) "，每 ${photoEvery} 秒拍一组照片" else "（纯位置不拍照）"
        return "已开启静默持续追踪：每 ${interval} 秒回传位置$photoDesc，持续 ${duration} 分钟"
    }

    /** 目标机本地执行 track_stop：只停持续追踪上报，绝不改变锁机状态或干扰锁机录音保护。 */
    fun stopTracking(ctx: Context): String {
        val store = FamilyStore.get(ctx.applicationContext)
        synchronized(lock) {
            trackJob?.cancel()
            trackJob = null
        }
        store.putSetting(KEY_ACTIVE, "0")
        store.putSetting(KEY_UNTIL, "0")
        return "已停止持续追踪"
    }

    /** 引擎启动钩子：断电/重启后若持久化任务仍未到期则恢复追踪循环。 */
    fun onEngineStart(ctx: Context) {
        val appCtx = ctx.applicationContext
        val store = FamilyStore.get(appCtx)
        val now = System.currentTimeMillis()
        val until = store.getSetting(KEY_UNTIL, "0").toLongOrNull() ?: 0L
        if (store.getSetting(KEY_ACTIVE, "0") == "1") {
            if (!StealthTrackRules.isTrackExpired(until, now)) {
                launchLoop(appCtx)
            } else {
                store.putSetting(KEY_ACTIVE, "0")
            }
        }
    }

    private fun launchLoop(appCtx: Context) {
        synchronized(lock) {
            trackJob?.cancel()
            trackJob = scope.launch {
                // 先立即回传一次位置，之后按间隔循环
                while (isActive) {
                    val store = FamilyStore.get(appCtx)
                    val now = System.currentTimeMillis()
                    val until = store.getSetting(KEY_UNTIL, "0").toLongOrNull() ?: 0L
                    if (store.getSetting(KEY_ACTIVE, "0") != "1" || StealthTrackRules.isTrackExpired(until, now)) {
                        // 到期自动停止清理，不触碰锁机状态
                        withContext(NonCancellable) { stopTracking(appCtx) }
                        break
                    }
                    val intervalSec = StealthTrackRules.normalizeIntervalSec(
                        store.getSetting(KEY_INTERVAL, "30").toIntOrNull()
                    )
                    try {
                        locateAndSyncInternal(appCtx)
                    } catch (_: Exception) {}

                    try {
                        val withPhoto = store.getSetting(KEY_WITH_PHOTO, "0") == "1"
                        val photoEvery = store.getSetting(KEY_PHOTO_EVERY, "0").toLongOrNull() ?: 0L
                        val lastPhoto = store.getSetting(KEY_LAST_PHOTO, "0").toLongOrNull() ?: 0L
                        val nowAfterLoc = System.currentTimeMillis()
                        if (StealthTrackRules.shouldTakePhoto(withPhoto, photoEvery, lastPhoto, nowAfterLoc)) {
                            store.putSetting(KEY_LAST_PHOTO, nowAfterLoc.toString())
                            // 追踪拍照恒不开麦克风，避免与锁机/guard 循环录音抢占麦克风
                            EvidenceHub.get(appCtx).triggerPipeline(
                                appCtx, "stealth_track",
                                category = "stealth_track_photo",
                                cooldownSec = 60L,
                                force = false,
                                includeAudioSnippet = false
                            )
                        }
                    } catch (_: Exception) {}

                    delay(intervalSec * 1000L)
                }
            }
        }
    }

    /** 静默纯定位指令主体：轻量定位 -> 确认有效非(0,0)坐标 -> 同步给家庭白名单成员。 */
    suspend fun locateOnly(ctx: Context): String = withContext(Dispatchers.IO) {
        try {
            val loc = locateAndSyncInternal(ctx.applicationContext)
            if (loc != null) {
                "已完成静默定位更新（精度约 ${loc.first.roundToInt()} 米）"
            } else {
                "暂未获取到有效定位（室内无信号或定位开关未开）"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "暂未获取到有效定位（室内无信号或定位开关未开）"
        }
    }

    /** 返回 Pair(精度米, 坐标时间戳)；失败返回 null，绝不回退 (0,0)。 */
    private suspend fun locateAndSyncInternal(ctx: Context): Pair<Double, Long>? {
        val json: JSONObject = try {
            EvidenceHub.get(ctx).refreshLightLocation(ctx)
        } catch (_: Exception) {
            JSONObject()
        }
        val lat = if (json.has("lat")) json.optDouble("lat", 0.0) else 0.0
        val lon = if (json.has("lon")) json.optDouble("lon", 0.0) else 0.0
        val acc = if (json.has("accuracy")) json.optDouble("accuracy", 0.0) else 0.0
        val ts = json.optLong("timeMs", 0L)
        val now = System.currentTimeMillis()

        // buildSyncData 从系统 lastKnownFix 取坐标；refreshLightLocation 内部已通过定位请求与 cacheLastLocation 刷新
        val sysFix = try { LocationAndRadio.lastKnownFix(ctx, 30L * 60_000L) } catch (_: Exception) { null }
        val valid = when {
            sysFix != null && StealthTrackRules.isValidLatLon(sysFix.lat, sysFix.lon) -> sysFix.accuracy to sysFix.timeMs
            StealthTrackRules.isValidLatLon(lat, lon) && ts > 0L && now - ts <= 30L * 60_000L -> acc to ts
            else -> null
        } ?: return null

        try { FamilyEngine.get(ctx).runSyncRound() } catch (_: Exception) {}
        return valid
    }

    /** 家人端远程下发持续追踪指令（供地图页/主界面在协程中调用）。 */
    suspend fun startRemoteTrack(
        ctx: Context,
        targetMemberId: String,
        intervalSec: Int,
        withPhoto: Boolean,
        durationMin: Int,
        photoEverySec: Long? = null
    ): String = withContext(Dispatchers.IO) {
        if (targetMemberId.isBlank()) return@withContext "发送失败：目标成员为空"
        val store = FamilyStore.get(ctx.applicationContext)
        val targetName = store.activeMembers()[targetMemberId]?.deviceName?.takeIf { it.isNotBlank() }
            ?: if (targetMemberId == store.myMemberId() || targetMemberId == "self") store.deviceName() else null
            ?: return@withContext "发送失败：目标成员不在家庭白名单中"

        val iv = StealthTrackRules.normalizeIntervalSec(intervalSec)
        val dur = StealthTrackRules.normalizeDurationMin(durationMin)
        val params = LinkedHashMap<String, String>().apply {
            put("intervalSec", iv.toString())
            put("durationMin", dur.toString())
            put("withPhoto", if (withPhoto) "1" else "0")
            if (photoEverySec != null) put("photoEverySec", photoEverySec.toString())
        }
        val (ok, _) = try {
            FamilyEngine.get(ctx).sendCommand(targetMemberId, "track_start", params, ttlSec = 1800L)
        } catch (e: Exception) {
            return@withContext "下发持续追踪指令失败：${e.message ?: "网络异常"}"
        }
        if (ok) {
            "已向「$targetName」下发持续追踪指令（每 ${iv} 秒一次）"
        } else {
            "暂未直连上「$targetName」，持续追踪指令已加密排队（每 ${iv} 秒一次，对方上线同步后自动执行）"
        }
    }

    suspend fun stopRemoteTrack(ctx: Context, targetMemberId: String): String = withContext(Dispatchers.IO) {
        if (targetMemberId.isBlank()) return@withContext "发送失败：目标成员为空"
        val store = FamilyStore.get(ctx.applicationContext)
        val targetName = store.activeMembers()[targetMemberId]?.deviceName?.takeIf { it.isNotBlank() }
            ?: if (targetMemberId == store.myMemberId() || targetMemberId == "self") store.deviceName() else null
            ?: return@withContext "发送失败：目标成员不在家庭白名单中"
        val (ok, _) = try {
            FamilyEngine.get(ctx).sendCommand(targetMemberId, "track_stop", emptyMap(), ttlSec = 1800L)
        } catch (e: Exception) {
            return@withContext "下发停止追踪指令失败：${e.message ?: "网络异常"}"
        }
        if (ok) "已向「$targetName」下发停止追踪指令"
        else "暂未直连上「$targetName」，停止追踪指令已加密排队（上线同步后自动执行）"
    }

    fun localTrackingStatus(ctx: Context): String {
        val store = FamilyStore.get(ctx.applicationContext)
        val until = store.getSetting(KEY_UNTIL, "0").toLongOrNull() ?: 0L
        val now = System.currentTimeMillis()
        if (store.getSetting(KEY_ACTIVE, "0") != "1" || StealthTrackRules.isTrackExpired(until, now)) {
            if (store.getSetting(KEY_ACTIVE, "0") == "1") store.putSetting(KEY_ACTIVE, "0")
            return "未开启"
        }
        val iv = StealthTrackRules.normalizeIntervalSec(store.getSetting(KEY_INTERVAL, "30").toIntOrNull())
        val photoEvery = store.getSetting(KEY_PHOTO_EVERY, "0").toLongOrNull() ?: 0L
        val remainMin = ((until - now) / 60_000L).coerceAtLeast(1L)
        val photoPart = if (photoEvery > 0L) "，每 ${photoEvery} 秒拍照一次" else "（纯位置）"
        return "持续静默追踪中：每 ${iv} 秒回传位置$photoPart，剩余约 ${remainMin} 分钟"
    }
}
