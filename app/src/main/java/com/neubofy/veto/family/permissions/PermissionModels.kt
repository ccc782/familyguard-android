/*
 * FamilyGuard Phase 1 - 九大类权限模型与纯策略引擎
 * License: GNU General Public License v3.0 (GPL-3.0)，底座源自 Veto（GPL-3.0）
 * 本文件严禁 import Android 类，保证可在 JVM 单元测试直接验证版本与聚合逻辑。
 */
package com.neubofy.veto.family.permissions

enum class PermissionCategory(val order: Int, val title: String) {
    ACCESSIBILITY(1, "无障碍服务"),
    RUNTIME_BASIC(2, "基础运行时权限"),
    BATTERY_OPT(3, "电池优化白名单"),
    DEVICE_ADMIN(4, "设备管理员 / 可选 DO"),
    DND(5, "勿扰权限"),
    OVERLAY(6, "悬浮窗权限"),
    EXACT_ALARM(7, "精确闹钟权限"),
    VENDOR_AUTOSTART(8, "厂商自启动"),
    MIUI_BG_POPUP(9, "小米/红米后台弹出界面权限");

    companion object {
        val ordered: List<PermissionCategory> = values().sortedBy { it.order }
    }
}

enum class GrantState(val label: String, val countsAsReady: Boolean) {
    GRANTED("已开启", true),
    NOT_APPLICABLE("本机版本/品牌无需", true),
    MANUAL_CONFIRMED("已手动确认开启", true),
    PARTIAL("部分开启", false),
    DENIED("未开启", false),
    MANUAL_CONFIRM_NEEDED("待手动开启确认", false)
}

enum class RequestKind {
    NONE,
    RUNTIME_PERMISSION,          // ActivityCompat.requestPermissions 弹系统原生授权框（用户手动点击）
    SYSTEM_SETTING,              // 跳系统设置页（用户手动拨开关）
    A11Y_SETTINGS_MANUAL,        // 跳系统无障碍设置页（必须用户手动开启）
    DEVICE_ADMIN_PAGE,           // ACTION_ADD_DEVICE_ADMIN 激活确认页（用户手动激活）
    DO_GUIDE,                    // 展示可选 Device Owner 手动 ADB 指引（不自动执行）
    NOTIFY_SETTINGS,             // 跳应用通知设置页（低版本无运行时通知权限时手动开启）
    VENDOR_SETTINGS_PAGE,        // 厂商自启动/权限设置页（用户手动开启）
    MANUAL_CONFIRM_MARK,         // 用户确认已在厂商页开启后，记录手动确认标记
    MANUAL_CONFIRM_RESET         // 用户反馈实际未开启或主动重置手动确认标记
}

data class ManualConfirmRecord(val confirmedAtMs: Long = 0L, val lastVisitedMs: Long = 0L)

object ManualPermissionRules {
    fun onVisited(rec: ManualConfirmRecord, nowMs: Long): ManualConfirmRecord = rec.copy(lastVisitedMs = nowMs)
    fun onConfirmed(rec: ManualConfirmRecord, nowMs: Long): ManualConfirmRecord = rec.copy(confirmedAtMs = nowMs)
    fun onReset(): ManualConfirmRecord = ManualConfirmRecord()
    fun isConfirmed(rec: ManualConfirmRecord): Boolean = rec.confirmedAtMs > 0L && rec.lastVisitedMs <= rec.confirmedAtMs
}

data class SubPermissionState(
    val key: String,
    val label: String,
    val state: GrantState,
    val detail: String = "",
    val requestKind: RequestKind = RequestKind.NONE,
    val permissions: List<String> = emptyList()
)

data class CategoryPermissionState(
    val category: PermissionCategory,
    val overall: GrantState,
    val subItems: List<SubPermissionState>,
    val nextSub: SubPermissionState?
)

/** 纯策略引擎：所有 API 版本分支与状态汇总逻辑集中于此，保证分版本适配可单测、不伪造结果。 */
object PermissionPolicyEngine {

    fun needsBackgroundLocationPermission(sdk: Int): Boolean = sdk >= 29 // Android 10+
    fun needsBluetoothRuntimePermission(sdk: Int): Boolean = sdk >= 31   // Android 12+
    fun needsPostNotificationsRuntime(sdk: Int): Boolean = sdk >= 33     // Android 13+
    fun needsExactAlarmPermission(sdk: Int): Boolean = sdk >= 31          // Android 12+
    fun needsPhoneNumbersPermission(sdk: Int): Boolean = sdk >= 26        // Android 8.0+

    /**
     * 后台定位严格分阶段：前台未授予时绝不允许跳到后台阶段（尤其 API 30+ 直接请求后台会被系统忽略）。
     */
    fun locationNextAction(sdk: Int, foregroundGranted: Boolean, backgroundGranted: Boolean): RequestKind {
        if (!foregroundGranted) return RequestKind.RUNTIME_PERMISSION
        if (!needsBackgroundLocationPermission(sdk)) return RequestKind.NONE
        if (backgroundGranted) return RequestKind.NONE
        // API 29 用单独系统弹窗；API 30+ 系统会将 requestPermissions 路由到位置设置页由用户手动选“始终允许”
        return RequestKind.RUNTIME_PERMISSION
    }

    fun notificationNextAction(sdk: Int, notificationsEnabledBySystem: Boolean, runtimeGranted: Boolean): RequestKind {
        if (needsPostNotificationsRuntime(sdk)) {
            if (!runtimeGranted || !notificationsEnabledBySystem) return RequestKind.RUNTIME_PERMISSION
            return RequestKind.NONE
        }
        // Android 12L 及以下无 POST_NOTIFICATIONS 运行时权限，但必须检查系统总开关，识别用户撤销
        return if (notificationsEnabledBySystem) RequestKind.NONE else RequestKind.NOTIFY_SETTINGS
    }

    fun bluetoothNextAction(sdk: Int, connectGranted: Boolean, scanGranted: Boolean): RequestKind {
        if (!needsBluetoothRuntimePermission(sdk)) return RequestKind.NONE
        if (connectGranted && scanGranted) return RequestKind.NONE
        return RequestKind.RUNTIME_PERMISSION
    }

    fun exactAlarmState(sdk: Int, canScheduleExactAlarms: Boolean): GrantState {
        if (!needsExactAlarmPermission(sdk)) return GrantState.NOT_APPLICABLE
        return if (canScheduleExactAlarms) GrantState.GRANTED else GrantState.DENIED
    }

    /** 厂商识别纯字符串规则，便于 JVM 测试各国产 ROM。 */
    fun vendorBrandKey(manufacturer: String): String {
        val m = manufacturer.lowercase().trim()
        return when {
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> "xiaomi"
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") -> "oppo"
            m.contains("vivo") || m.contains("iqoo") -> "vivo"
            m.contains("huawei") || m.contains("honor") -> "huawei"
            m.contains("samsung") -> "samsung"
            else -> "other"
        }
    }

    fun supportsAutostartStrategy(manufacturer: String): Boolean =
        vendorBrandKey(manufacturer) in setOf("xiaomi", "oppo", "vivo", "huawei", "samsung")

    fun supportsMiuiBgPopup(manufacturer: String): Boolean =
        vendorBrandKey(manufacturer) == "xiaomi"

    /** 汇总一个权限类别：全适用子项均 ready 才算 GRANTED；无 ready 为 DENIED（若含待手动确认项则显示待确认）；部分就绪为 PARTIAL。 */
    fun aggregateCategory(cat: PermissionCategory, subs: List<SubPermissionState>): CategoryPermissionState {
        val applicableSubs = subs.filter { it.state != GrantState.NOT_APPLICABLE }
        val overall = when {
            subs.isNotEmpty() && subs.all { it.state == GrantState.NOT_APPLICABLE } -> GrantState.NOT_APPLICABLE
            applicableSubs.isEmpty() -> GrantState.NOT_APPLICABLE
            applicableSubs.all { it.state.countsAsReady } ->
                if (applicableSubs.any { it.state == GrantState.MANUAL_CONFIRMED }) GrantState.MANUAL_CONFIRMED
                else GrantState.GRANTED
            applicableSubs.none { it.state.countsAsReady } -> {
                if (applicableSubs.all { it.state == GrantState.MANUAL_CONFIRM_NEEDED }) GrantState.MANUAL_CONFIRM_NEEDED
                else GrantState.DENIED
            }
            else -> GrantState.PARTIAL
        }
        val nextSub = subs.firstOrNull { !it.state.countsAsReady && it.requestKind != RequestKind.NONE }
        return CategoryPermissionState(cat, overall, subs, nextSub)
    }

    /** 返回 Pair(已就绪类别数, 适用类别总数)；NOT_APPLICABLE 计入就绪。 */
    fun computeReadyStats(categories: List<CategoryPermissionState>): Pair<Int, Int> {
        val applicable = categories.filter { it.overall != GrantState.NOT_APPLICABLE }
        val ready = applicable.count { it.overall.countsAsReady }
        return Pair(ready, applicable.size)
    }

    /** 返回 Triple(系统实时 GRANTED 数, MANUAL_CONFIRMED 手动确认就绪数, 适用类别总数 T)，满足 S+M<=T。 */
    fun computeReadyBreakdown(categories: List<CategoryPermissionState>): Triple<Int, Int, Int> {
        val applicable = categories.filter { it.overall != GrantState.NOT_APPLICABLE }
        val sysGranted = applicable.count { it.overall == GrantState.GRANTED }
        val manualConfirmed = applicable.count { it.overall == GrantState.MANUAL_CONFIRMED }
        return Triple(sysGranted, manualConfirmed, applicable.size)
    }
}
