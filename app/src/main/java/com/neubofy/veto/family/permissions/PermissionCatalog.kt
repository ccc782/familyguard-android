/*
 * FamilyGuard Phase 1 - 九大类权限系统状态采集与手动授权跳转目录
 * License: GNU General Public License v3.0 (GPL-3.0)
 * 安全约束：只检测状态与跳转系统页/弹系统框（用户手动确认），不做无障碍代点、不静默授权、不代开无障碍。
 */
package com.neubofy.veto.family.permissions

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlarmManager
import android.app.admin.DevicePolicyManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.app.ActivityCompat
import com.neubofy.veto.family.a11y.FamilyA11yService
import com.neubofy.veto.family.lock.LockController
import com.neubofy.veto.permissions.BatteryOptimizationsPermission
import com.neubofy.veto.permissions.CameraPermission
import com.neubofy.veto.permissions.DeviceAdminPermission
import com.neubofy.veto.permissions.DoNotDisturbAccessPermission
import com.neubofy.veto.permissions.LocationPermission
import com.neubofy.veto.permissions.OverlayPermission
import com.neubofy.veto.permissions.RecordAudioPermission

object PermissionCatalog {

    const val REQUEST_CODE_RUNTIME = 73101
    private const val STORE_CONFIRM_PREFIX = "perm_manual_confirm_"

    private val camPerm = CameraPermission()
    private val micPerm = RecordAudioPermission()
    private val locPerm = LocationPermission()
    private val battPerm = BatteryOptimizationsPermission()
    private val adminPerm = DeviceAdminPermission()
    private val dndPerm = DoNotDisturbAccessPermission()
    private val overlayPerm = OverlayPermission()

    private fun granted(ctx: Context, perm: String) =
        ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    /** 无障碍：同时核对系统安全设置开启列表与 AccessibilityManager 实际启用列表，并附连接状态。 */
    private fun evaluateAccessibility(ctx: Context): CategoryPermissionState {
        val inSecure = FamilyA11yService.isEnabledInSettings(ctx)
        val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledByAm = try {
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                it.resolveInfo?.serviceInfo?.packageName == ctx.packageName
            }
        } catch (_: Exception) { inSecure }
        val isOn = inSecure && enabledByAm
        val sub = SubPermissionState(
            key = "a11y_manual",
            label = "家庭守护安全辅助（手动开启）",
            state = if (isOn) GrantState.GRANTED else GrantState.DENIED,
            detail = if (isOn) "服务${if (FamilyA11yService.isConnected) "已连接" else "开关已开、待绑定"}" else "需你本人在系统无障碍设置中手动开启，软件不代点",
            requestKind = if (isOn) RequestKind.NONE else RequestKind.A11Y_SETTINGS_MANUAL
        )
        return PermissionPolicyEngine.aggregateCategory(PermissionCategory.ACCESSIBILITY, listOf(sub))
    }

    private fun evaluateRuntimeBasic(ctx: Context): CategoryPermissionState {
        val sdk = Build.VERSION.SDK_INT
        val subs = ArrayList<SubPermissionState>()

        val camOk = camPerm.isGranted(ctx)
        subs.add(SubPermissionState("cam", "相机权限", if (camOk) GrantState.GRANTED else GrantState.DENIED,
            detail = "用于防盗取证拍照", requestKind = if (camOk) RequestKind.NONE else RequestKind.RUNTIME_PERMISSION,
            permissions = listOf("android.permission.CAMERA")))

        val micOk = micPerm.isGranted(ctx)
        subs.add(SubPermissionState("mic", "麦克风权限", if (micOk) GrantState.GRANTED else GrantState.DENIED,
            detail = "用于现场录音取证", requestKind = if (micOk) RequestKind.NONE else RequestKind.RUNTIME_PERMISSION,
            permissions = listOf("android.permission.RECORD_AUDIO")))

        // 定位分阶段：前台定位与后台定位分开成两个子项显示，后台阶段严格在前台授权后才触发
        val fgLoc = locPerm.isForegroundGranted(ctx)
        subs.add(SubPermissionState("loc_fg", "前台精确定位（阶段 1）", if (fgLoc) GrantState.GRANTED else GrantState.DENIED,
            detail = if (fgLoc) "前台定位已授予" else "第一步先授予前台位置权限", requestKind = if (fgLoc) RequestKind.NONE else RequestKind.RUNTIME_PERMISSION,
            permissions = listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")))

        val bgApplicable = PermissionPolicyEngine.needsBackgroundLocationPermission(sdk)
        val bgLoc = locPerm.isBackgroundGranted(ctx)
        val bgAction = PermissionPolicyEngine.locationNextAction(sdk, fgLoc, bgLoc)
        val bgState = if (!bgApplicable) GrantState.NOT_APPLICABLE else if (bgLoc) GrantState.GRANTED else GrantState.DENIED
        val bgDetail = when {
            !bgApplicable -> "Android 7～9 无单独后台定位权限，前台定位即可后台定位"
            bgLoc -> "后台定位（始终允许）已开启"
            !fgLoc -> "请先完成阶段 1 前台定位授权后再开后台定位（严格分阶段）"
            sdk >= 30 -> "Android 11+ 请手动选择「始终允许」（跳系统位置设置页由你本人点击）"
            else -> "请单独授予后台位置权限"
        }
        subs.add(SubPermissionState("loc_bg", "后台定位（阶段 2）", bgState, detail = bgDetail,
            requestKind = if (bgAction == RequestKind.RUNTIME_PERMISSION && bgApplicable) RequestKind.RUNTIME_PERMISSION else RequestKind.NONE,
            permissions = if (bgApplicable) listOf("android.permission.ACCESS_BACKGROUND_LOCATION") else emptyList()))

        // 电话：READ_PHONE_STATE 为核心子项；READ_PHONE_NUMBERS（API 26+）为独立子项展示
        val phoneStateOk = granted(ctx, "android.permission.READ_PHONE_STATE")
        subs.add(SubPermissionState("phone_state", "电话状态读取", if (phoneStateOk) GrantState.GRANTED else GrantState.DENIED,
            detail = "识别来电与通话状态", requestKind = if (phoneStateOk) RequestKind.NONE else RequestKind.RUNTIME_PERMISSION,
            permissions = listOf("android.permission.READ_PHONE_STATE")))

        if (PermissionPolicyEngine.needsPhoneNumbersPermission(sdk)) {
            val pnOk = granted(ctx, "android.permission.READ_PHONE_NUMBERS")
            subs.add(SubPermissionState("phone_num", "本机号码读取（辅助）", if (pnOk) GrantState.GRANTED else GrantState.DENIED,
                detail = "读取 SIM 号码辅助取证（可选，状态独立展示）", requestKind = if (pnOk) RequestKind.NONE else RequestKind.RUNTIME_PERMISSION,
                permissions = listOf("android.permission.READ_PHONE_NUMBERS")))
        }

        // 通知：API 33+ 运行时权限 + 全版本系统通知总开关（识别用户撤销通知）
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notifMaster = nm.areNotificationsEnabled()
        val notifRuntime = if (PermissionPolicyEngine.needsPostNotificationsRuntime(sdk)) granted(ctx, "android.permission.POST_NOTIFICATIONS") else true
        val notifOk = notifMaster && notifRuntime
        val notifAction = PermissionPolicyEngine.notificationNextAction(sdk, notifMaster, notifRuntime)
        subs.add(SubPermissionState("notif", "系统通知权限", if (notifOk) GrantState.GRANTED else GrantState.DENIED,
            detail = if (notifOk) "通知总开关已开启" else if (sdk >= 33 && !notifRuntime) "Android 13+ 通知运行时权限未授予（通知被拒时会拦截提示）" else "系统通知总开关被关闭（撤销已识别）",
            requestKind = notifAction,
            permissions = listOf("android.permission.POST_NOTIFICATIONS")))

        // 蓝牙：API 31+ 需要 BLUETOOTH_CONNECT + BLUETOOTH_SCAN 运行时权限
        val connectOk = if (PermissionPolicyEngine.needsBluetoothRuntimePermission(sdk)) granted(ctx, "android.permission.BLUETOOTH_CONNECT") else true
        val scanOk = if (PermissionPolicyEngine.needsBluetoothRuntimePermission(sdk)) granted(ctx, "android.permission.BLUETOOTH_SCAN") else true
        val btState = when {
            PermissionPolicyEngine.needsBluetoothRuntimePermission(sdk) && connectOk && scanOk -> GrantState.GRANTED
            !PermissionPolicyEngine.needsBluetoothRuntimePermission(sdk) -> GrantState.GRANTED // 普通权限系统自动授予
            else -> GrantState.PARTIAL
        }
        val btPerms = ArrayList<String>()
        if (PermissionPolicyEngine.needsBluetoothRuntimePermission(sdk)) {
            btPerms.add("android.permission.BLUETOOTH_CONNECT")
            btPerms.add("android.permission.BLUETOOTH_SCAN")
        }
        subs.add(SubPermissionState("bt", "蓝牙连接与搜索", btState,
            detail = if (PermissionPolicyEngine.needsBluetoothRuntimePermission(sdk)) "Android 12+ 需授予附近设备权限（当前连接${if (connectOk) "√" else "×"} 搜索${if (scanOk) "√" else "×"}）" else "本版本蓝牙为普通权限无需弹窗",
            requestKind = if (PermissionPolicyEngine.bluetoothNextAction(sdk, connectOk, scanOk) == RequestKind.RUNTIME_PERMISSION) RequestKind.RUNTIME_PERMISSION else RequestKind.NONE,
            permissions = btPerms))

        // 第 2 类核心汇总：排除纯辅助的「本机号码读取」参与总状态判定，但子项仍完整显示
        val coreSubs = subs.filter { it.key != "phone_num" }
        val coreAgg = PermissionPolicyEngine.aggregateCategory(PermissionCategory.RUNTIME_BASIC, coreSubs)
        return coreAgg.copy(subItems = subs, nextSub = coreAgg.nextSub ?: subs.firstOrNull { !it.state.countsAsReady && it.requestKind != RequestKind.NONE })
    }

    private fun simpleCat(cat: PermissionCategory, ok: Boolean, label: String, detailOk: String, detailNo: String, requestKind: RequestKind, extraNote: String = ""): CategoryPermissionState {
        val sub = SubPermissionState(cat.name.lowercase(), label, if (ok) GrantState.GRANTED else GrantState.DENIED,
            detail = if (ok) detailOk else detailNo + extraNote, requestKind = if (ok) RequestKind.NONE else requestKind)
        return PermissionPolicyEngine.aggregateCategory(cat, listOf(sub))
    }

    private fun evaluateExactAlarm(ctx: Context): CategoryPermissionState {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val st = PermissionPolicyEngine.exactAlarmState(Build.VERSION.SDK_INT, if (Build.VERSION.SDK_INT >= 31) am.canScheduleExactAlarms() else true)
        val sub = SubPermissionState("exact_alarm", "精确闹钟（定时唤醒）", st,
            detail = when (st) {
                GrantState.NOT_APPLICABLE -> "Android 11 及以下系统默认允许精确闹钟，无需单独开启"
                GrantState.GRANTED -> "已允许使用精确闹钟"
                else -> "请跳转系统「闹钟和提醒」页手动允许本应用"
            },
            requestKind = if (st == GrantState.DENIED) RequestKind.SYSTEM_SETTING else RequestKind.NONE)
        return PermissionPolicyEngine.aggregateCategory(PermissionCategory.EXACT_ALARM, listOf(sub))
    }

    private fun evaluateVendorAutostart(ctx: Context): CategoryPermissionState {
        val mfr = Build.MANUFACTURER ?: ""
        val brand = PermissionPolicyEngine.vendorBrandKey(mfr)
        if (!PermissionPolicyEngine.supportsAutostartStrategy(mfr)) {
            val sub = SubPermissionState("autostart", "厂商自启动", GrantState.NOT_APPLICABLE,
                detail = "未识别到需适配的自启动厂商（$mfr），按标准 Android 后台策略运行", requestKind = RequestKind.NONE)
            return PermissionPolicyEngine.aggregateCategory(PermissionCategory.VENDOR_AUTOSTART, listOf(sub))
        }
        val hasPage = vendorAutostartIntents(ctx, brand).isNotEmpty()
        val agg = manualConfirmCategory(ctx, PermissionCategory.VENDOR_AUTOSTART, "autostart", brand)
        // 未找到厂商私有页时回退系统应用详情页，仍在 detail 中如实说明
        return if (!hasPage) agg.copy(subItems = agg.subItems.map { s ->
            if (s.requestKind == RequestKind.VENDOR_SETTINGS_PAGE) s.copy(
                detail = s.detail + "（未识别到厂商专属自启动页，将回退系统应用详情页）"
            ) else s
        }, nextSub = agg.nextSub) else agg
    }

    private fun evaluateMiuiBgPopup(ctx: Context): CategoryPermissionState {
        val mfr = Build.MANUFACTURER ?: ""
        if (!PermissionPolicyEngine.supportsMiuiBgPopup(mfr)) {
            val sub = SubPermissionState("miui_bg", "小米/红米后台弹出界面", GrantState.NOT_APPLICABLE,
                detail = "非小米/红米设备（$mfr），此厂商专属权限不适用", requestKind = RequestKind.NONE)
            return PermissionPolicyEngine.aggregateCategory(PermissionCategory.MIUI_BG_POPUP, listOf(sub))
        }
        return manualConfirmCategory(ctx, PermissionCategory.MIUI_BG_POPUP, "miui_bg_go", "xiaomi")
    }

    /** 第 8/9 类适用时的固定子项：去设置页 + 手动确认（始终显示）+ 重置（仅已确认时显示，不参与未就绪拉低）。 */
    private fun manualConfirmCategory(
        ctx: Context,
        cat: PermissionCategory,
        subKey: String,
        brand: String
    ): CategoryPermissionState {
        val rec = readManualConfirm(ctx, cat)
        val confirmed = ManualPermissionRules.isConfirmed(rec)
        val st = if (confirmed) GrantState.MANUAL_CONFIRMED else GrantState.MANUAL_CONFIRM_NEEDED
        val fmtFull = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA)
        val fmtShort = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA)
        val sub = SubPermissionState(
            key = subKey,
            label = "去系统设置页手动开启",
            state = st,
            detail = when {
                confirmed -> "当前已手动确认开启（品牌：$brand，确认于 ${fmtFull.format(java.util.Date(rec.confirmedAtMs))}，非系统 API 实时检测）"
                rec.confirmedAtMs > 0L -> "上次确认后再次进入过设置页，系统开关可能有变动，请核对后重新确认"
                else -> "尚未手动确认开启（品牌：$brand；厂商私有开关无系统查询接口，请开启后点确认）"
            },
            requestKind = RequestKind.VENDOR_SETTINGS_PAGE
        )
        val confirmDetail = when {
            confirmed -> "确认于 ${fmtFull.format(java.util.Date(rec.confirmedAtMs))}（非系统 API 实时检测）"
            rec.confirmedAtMs > 0L && rec.lastVisitedMs > rec.confirmedAtMs ->
                "曾于 ${fmtShort.format(java.util.Date(rec.lastVisitedMs))} 后再次进入设置页，系统开关可能有变动，请核对后重新确认"
            else -> "无系统查询 API，请手动开启后点此确认"
        }
        val confirmSub = SubPermissionState(
            key = subKey.removeSuffix("_go") + "_confirm",
            label = "我确认已开启（手动确认）",
            state = st,
            detail = confirmDetail,
            requestKind = RequestKind.MANUAL_CONFIRM_MARK
        )
        val subs = ArrayList<SubPermissionState>()
        subs.add(sub)
        subs.add(confirmSub)
        if (confirmed) {
            subs.add(SubPermissionState(
                key = subKey.removeSuffix("_go") + "_reset",
                label = "未开启 / 重置确认",
                // state 用 MANUAL_CONFIRMED 避免非阻塞动作按钮把已确认类别拉成 PARTIAL；UI 单独渲染为橙色重置按钮
                state = GrantState.MANUAL_CONFIRMED,
                detail = "点击可撤销本次手动确认标记（非系统状态检测）",
                requestKind = RequestKind.MANUAL_CONFIRM_RESET
            ))
        }
        val agg = PermissionPolicyEngine.aggregateCategory(cat, subs)
        return agg.copy(nextSub = sub)
    }

    private fun readManualConfirm(ctx: Context, cat: PermissionCategory): ManualConfirmRecord {
        return try {
            val raw = com.neubofy.veto.family.core.FamilyStore.get(ctx)
                .getSetting(STORE_CONFIRM_PREFIX + cat.name, "").trim()
            when {
                raw.startsWith("{") -> {
                    val o = org.json.JSONObject(raw)
                    ManualConfirmRecord(o.optLong("confirmedAtMs", 0L), o.optLong("lastVisitedMs", 0L))
                }
                else -> {
                    val legacy = raw.toLongOrNull() ?: 0L
                    if (legacy > 0L) ManualConfirmRecord(confirmedAtMs = legacy, lastVisitedMs = 0L) else ManualConfirmRecord()
                }
            }
        } catch (_: Exception) { ManualConfirmRecord() }
    }

    private fun writeManualConfirm(ctx: Context, cat: PermissionCategory, rec: ManualConfirmRecord) {
        val json = org.json.JSONObject()
            .put("confirmedAtMs", rec.confirmedAtMs)
            .put("lastVisitedMs", rec.lastVisitedMs)
            .toString()
        com.neubofy.veto.family.core.FamilyStore.get(ctx)
            .putSetting(STORE_CONFIRM_PREFIX + cat.name, json)
    }

    fun evaluateAll(ctx: Context): List<CategoryPermissionState> {
        val adminOk = adminPerm.isGranted(ctx)
        val adminSubs = listOf(
            SubPermissionState("admin_active", "设备管理员激活", if (adminOk) GrantState.GRANTED else GrantState.DENIED,
                detail = if (adminOk) "设备管理员已激活" else "需在系统激活确认页手动点击激活",
                requestKind = if (adminOk) RequestKind.NONE else RequestKind.DEVICE_ADMIN_PAGE),
            SubPermissionState("do_optional", "Device Owner（可选最高防拆）",
                if (LockController.isDeviceOwner(ctx)) GrantState.GRANTED else GrantState.NOT_APPLICABLE,
                detail = if (LockController.isDeviceOwner(ctx)) "DO 已激活" else "可选增强项：需无账号/无多用户环境通过 ADB 手动激活，不强制、不计入缺项",
                requestKind = if (LockController.isDeviceOwner(ctx)) RequestKind.NONE else RequestKind.DO_GUIDE)
        )
        return listOf(
            evaluateAccessibility(ctx),
            evaluateRuntimeBasic(ctx),
            simpleCat(PermissionCategory.BATTERY_OPT, battPerm.isGranted(ctx), "忽略电池优化", "已在电池白名单中", "未加入电池优化白名单（后台可能被限制）", RequestKind.SYSTEM_SETTING),
            PermissionPolicyEngine.aggregateCategory(PermissionCategory.DEVICE_ADMIN, listOf(adminSubs[0])) .let { agg ->
                // 附 DO 可选展示子项，nextSub 仍指管理员激活
                agg.copy(subItems = adminSubs, nextSub = agg.nextSub)
            },
            simpleCat(PermissionCategory.DND, dndPerm.isGranted(ctx), "勿扰权限访问", "警报可穿透静音", "未授予勿扰权限访问", RequestKind.SYSTEM_SETTING),
            simpleCat(PermissionCategory.OVERLAY, overlayPerm.isGranted(ctx), "悬浮窗显示权限", "允许在其他应用上层显示", "未授予悬浮窗权限", RequestKind.SYSTEM_SETTING),
            evaluateExactAlarm(ctx),
            evaluateVendorAutostart(ctx),
            evaluateMiuiBgPopup(ctx)
        )
    }

    fun buildSummaryText(ctx: Context): String {
        val all = evaluateAll(ctx)
        val (sysGranted, manualConfirmed, total) = PermissionPolicyEngine.computeReadyBreakdown(all)
        val ready = sysGranted + manualConfirmed
        val lines = all.map { c ->
            val icon = when (c.overall) {
                GrantState.GRANTED -> "✅"
                GrantState.NOT_APPLICABLE -> "➖"
                GrantState.MANUAL_CONFIRMED -> "✅"
                GrantState.PARTIAL -> "⚠️"
                GrantState.MANUAL_CONFIRM_NEEDED -> "✋"
                else -> "❌"
            }
            "${c.category.order}. $icon ${c.category.title}：${c.overall.label}"
        }
        return "九大类权限检测结果：$ready/$total 类已就绪（系统检测 $sysGranted + 手动确认 $manualConfirmed）\n\n" + lines.joinToString("\n") +
            "\n\n说明：第 1～7 类由系统 API 实时检测；第 8/9 类无公开查询 API，仅以手动确认与确认时间为准，再次进入设置页或清除数据后需重新确认。➖ 表示本机版本/品牌无需开启。"
    }

    fun markManualConfirmed(ctx: Context, cat: PermissionCategory) {
        val next = ManualPermissionRules.onConfirmed(readManualConfirm(ctx, cat), System.currentTimeMillis())
        writeManualConfirm(ctx, cat, next)
    }

    private fun vendorAutostartIntents(ctx: Context, brand: String): List<Intent> {
        val cnList = when (brand) {
            "xiaomi" -> listOf(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
            "oppo" -> listOf(
                ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")
            )
            "vivo" -> listOf(
                ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
            )
            "huawei" -> listOf(
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")
            )
            "samsung" -> listOf(ComponentName("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"))
            else -> emptyList()
        }
        return cnList.map { cn -> Intent(Intent.ACTION_MAIN).apply { component = cn } }
            .filter { intent ->
                try { ctx.packageManager.resolveActivity(intent, 0) != null } catch (_: Exception) { false }
            }
    }

    /** 安全核心：只弹系统运行时授权框或跳系统设置页，用户本人手动操作；不做无障碍点击、不静默授权。 */
    fun performManualAction(activity: Activity, category: PermissionCategory, sub: SubPermissionState) {
        when (sub.requestKind) {
            RequestKind.NONE -> {}
            RequestKind.MANUAL_CONFIRM_MARK -> markManualConfirmed(activity, category)
            RequestKind.MANUAL_CONFIRM_RESET -> writeManualConfirm(activity, category, ManualPermissionRules.onReset())
            RequestKind.RUNTIME_PERMISSION -> {
                if (sub.permissions.isNotEmpty()) {
                    ActivityCompat.requestPermissions(activity, sub.permissions.toTypedArray(), REQUEST_CODE_RUNTIME)
                }
            }
            RequestKind.A11Y_SETTINGS_MANUAL -> {
                safeStart(activity, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            RequestKind.DEVICE_ADMIN_PAGE -> {
                val i = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                    putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, ComponentName(activity, com.neubofy.veto.receiver.DeviceAdminReceiver::class.java))
                }
                safeStart(activity, i)
            }
            RequestKind.NOTIFY_SETTINGS -> {
                val i = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))
                }
                safeStart(activity, i)
            }
            RequestKind.VENDOR_SETTINGS_PAGE -> {
                val brand = PermissionPolicyEngine.vendorBrandKey(Build.MANUFACTURER ?: "")
                val candidates = if (category == PermissionCategory.MIUI_BG_POPUP) {
                    listOf(Intent().apply {
                        component = ComponentName("com.miui.securitycenter", "com.miui.permcenter.permissions.AppPermissionsEditorActivity")
                        putExtra("pkg_name", activity.packageName)
                    })
                } else vendorAutostartIntents(activity, brand)
                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))
                var launched = false
                for (c in candidates) {
                    try {
                        activity.startActivity(c)
                        launched = true
                        break
                    } catch (_: Exception) {}
                }
                if (!launched) {
                    try {
                        activity.startActivity(fallback)
                        launched = true
                    } catch (_: Exception) {}
                }
                // 只有 startActivity（含回退）真正成功后才记录访问时间，避免未打开设置页误使已确认失效
                if (launched) {
                    val rec = ManualPermissionRules.onVisited(readManualConfirm(activity, category), System.currentTimeMillis())
                    writeManualConfirm(activity, category, rec)
                }
            }
            RequestKind.SYSTEM_SETTING -> {
                val pkgUri = Uri.parse("package:${activity.packageName}")
                val intent = when (category) {
                    PermissionCategory.BATTERY_OPT -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
                    PermissionCategory.DND -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                    PermissionCategory.OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
                    PermissionCategory.EXACT_ALARM -> if (Build.VERSION.SDK_INT >= 31) Intent("android.settings.REQUEST_SCHEDULE_EXACT_ALARM", pkgUri) else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                    else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                }
                safeStart(activity, intent)
            }
            RequestKind.DO_GUIDE -> {
                // 可选 DO 不在此方法内自动执行，由 Activity 弹窗展示手动命令说明
            }
        }
    }

    private fun safeStart(activity: Activity, intent: Intent) {
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            try {
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
            } catch (_: Exception) {}
        }
    }
}
