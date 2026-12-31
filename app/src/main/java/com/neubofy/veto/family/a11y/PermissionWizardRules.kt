package com.neubofy.veto.family.a11y

/**
 * Pure JVM-testable rule set for Accessibility "一键开启全部权限" auto-wizard.
 * Safety: NEVER click negative/destructive labels; only click known affirmative labels in setup mode.
 */
object PermissionWizardRules {

    val positiveButtonLabels = setOf(
        "允许", "始终允许", "仅在使用中允许", "使用应用时允许", "本次使用允许", "使用时允许",
        "激活", "激活设备管理器", "启用", "开启", "确定", "加入", "允许加入", "继续", "好", "去设置",
        "allow", "activate", "always allow", "while using the app", "allow all the time", "ok", "enable", "turn on"
    )

    val forbiddenLabels = setOf(
        "拒绝", "不允许", "取消", "暂不", "稍后", "禁止", "不激活", "删除", "卸载", "清除数据",
        "deny", "don't allow", "cancel", "reject", "no", "later"
    )

    private val settingsStepsPackages = setOf(
        "com.android.settings", "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.miui.securitycenter", "com.coloros.safecenter", "com.coloros.permissioncontroller", "android",
        "com.vivo.permissionmanager", "com.iqoo.secure", "com.huawei.systemmanager", "com.samsung.android.lool",
        "com.lbe.security.miui", "com.android.packageinstaller", "com.miui.packageinstaller",
        "com.coloros.packageinstaller", "com.coloros.safecenter.permission", "com.oplus.safecenter",
        "com.vivo.packageinstaller", "com.huawei.packageinstaller", "com.huawei.permissioncontroller"
    )

    // 向导期间属于系统设置/权限组件的窗口包名或前缀（这些窗口绝不触发“切到其他 App”退出）
    private val wizardSystemPrefixes = listOf(
        "android", "com.android.", "com.miui.", "com.lbe.", "com.coloros.", "com.oplus.", "com.heytap.",
        "com.vivo.", "com.iqoo.", "com.huawei.", "com.hihonor.", "com.samsung."
    )

    fun isSystemWizardWindow(pkg: String, myPackage: String): Boolean {
        if (pkg.isBlank() || pkg == myPackage) return false
        if (pkg in settingsStepsPackages) return true
        return wizardSystemPrefixes.any { pkg.startsWith(it) }
    }

    /** 只有用户真的切到第三方应用（如微信/游戏）时才取消自动权限向导 */
    fun isForeignAppWindowForWizard(pkg: String, myPackage: String): Boolean {
        if (pkg.isBlank() || pkg == myPackage) return false
        return !isSystemWizardWindow(pkg, myPackage)
    }

    /** 权限授予类窗口（可能是 Activity 而非 Dialog，如 MIUI GrantPermissionsActivity） */
    fun isPermissionGrantWindow(pkg: String, className: String?): Boolean {
        if (pkg.contains("permissioncontroller") || pkg.endsWith("packageinstaller") ||
            pkg.contains("packageinstaller.") || pkg == "com.lbe.security.miui" || pkg.contains("permissionmanager")
        ) return true
        val c = className.orEmpty()
        return c.contains("GrantPermissions", ignoreCase = true) || c.contains("PermissionRequest", ignoreCase = true)
    }

    const val STEP_BATTERY = "battery"
    const val STEP_DEVICE_ADMIN = "device_admin"
    const val STEP_DND = "dnd"
    const val STEP_OVERLAY = "overlay"
    const val STEP_APP_PERMISSIONS = "app_permissions"
    const val STEP_AUTOSTART = "autostart"
    const val STEP_EXACT_ALARM = "exact_alarm"
    const val STEP_BG_POPUP = "bg_popup"

    private val dangerousSwitchKeywords = listOf(
        "删除", "卸载", "清除", "清空", "撤销", "停用", "关闭", "强行停止", "结束运行", "移除",
        "remove", "uninstall", "delete", "clear", "revoke", "disable", "turn off", "force stop"
    )

    fun isPositiveLabel(label: String): Boolean {
        val l = label.trim().lowercase()
        if (l in forbiddenLabels) return false
        return l in positiveButtonLabels || positiveButtonLabels.any { l.startsWith(it) && l.length <= it.length + 4 }
    }

    fun isForbiddenLabel(label: String): Boolean = label.trim().lowercase() in forbiddenLabels

    /** Whether a window from given package can be acted upon while setup wizard is running. */
    fun shouldHandleWindow(pkg: String, wizardRunning: Boolean, wizardPackage: String): Boolean {
        if (!wizardRunning) return false
        if (pkg.isBlank() || pkg == wizardPackage) return false
        if (pkg in settingsStepsPackages || pkg.contains("permissioncontroller") || pkg.contains("bluetooth") || pkg.contains("securitycenter") || pkg.contains("safecenter") || pkg.contains("permissionmanager")) return true
        // 系统权限弹窗/安装器/系统设置子进程窗口也算系统窗口，不被当成第三方 App 误杀
        return isSystemWizardWindow(pkg, wizardPackage) && (pkg.contains("settings") || pkg.contains("permission") || pkg.contains("packageinstaller") || pkg.contains("lbe") || pkg == "android")
    }

    /** Given list of candidate text labels in current window, choose which button label to click (or null to instead toggle switch / scroll). */
    fun chooseButtonToClick(labels: List<String>): String? {
        // Priority exact safe positive labels in order of least ambiguous preference
        val priority = listOf(
            "允许", "始终允许", "仅在使用中允许", "使用应用时允许", "全部允许", "允许全部",
            "激活", "激活设备管理器", "开启", "启用", "确定", "加入白名单", "继续", "好",
            "allow", "always allow", "while using the app", "activate", "ok", "turn on"
        )
        for (p in priority) {
            for (l in labels) {
                if (l.trim().lowercase() == p.lowercase() && !isForbiddenLabel(l)) return l.trim()
            }
        }
        // Fallback to short safe positive labels (never forbidden labels)
        for (l in labels) {
            val t = l.trim()
            if (t.length <= 8 && isPositiveLabel(t) && !containsNegativeHint(t)) return t
        }
        return null
    }

    private val negativePhrases = listOf(
        "不允许", "不激活", "不同意", "不开启", "拒绝", "禁止", "暂不", "稍后", "取消", "否",
        "deny", "don't", "cancel", "not now", "not allow"
    )
    private fun containsNegativeHint(label: String): Boolean {
        val l = label.trim().lowercase()
        // 严禁用单字“不”模糊包含（整行说明如“开启后不限制后台”会被误杀）；只匹配明确否定短语
        return negativePhrases.any { l.contains(it) }
    }

    /** Classify whether a window class name represents a modal dialog (never toggle switches inside dialogs). */
    fun isDialogClassName(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        return className.contains("Dialog", ignoreCase = true) || className.contains("Alert", ignoreCase = true)
    }

    /** Whether a text label refers to our own app row in a system settings list. */
    fun isAppRowLabel(label: String?, appLabel: String = "家庭守护"): Boolean {
        if (label.isNullOrBlank()) return false
        val t = label.trim()
        return t.contains(appLabel) || t.equals("Veto", ignoreCase = true)
    }

    /**
     * Decide whether an unchecked Switch is allowed to be toggled ON.
     * Hard rules:
     * - never in a dialog window (dialogs use affirmative buttons instead);
     * - never for negative / destructive labels (删除/卸载/清除/停用/关闭/不允许/禁止/撤销...);
     * - otherwise only on known switch-page types and known permission/feature labels.
     */
    fun shouldToggleSwitch(stepType: String, inDialog: Boolean, label: String): Boolean {
        if (inDialog) return false
        val l = label.trim().lowercase()
        if (isForbiddenLabel(label) || containsNegativeHint(l)) return false
        if (dangerousSwitchKeywords.any { l.contains(it) }) return false
        return when (stepType) {
            STEP_DND -> listOf("勿扰", "免打扰", "静默", "允许", "家庭守护", "do not disturb", "dnd", "allow")
                .let { keys -> l.isBlank() || keys.any { k -> l.contains(k) } }
            STEP_OVERLAY -> listOf("显示", "悬浮", "上层", "其他", "家庭守护", "overlay", "display over", "draw over", "allow")
                .let { keys -> l.isBlank() || keys.any { k -> l.contains(k) } }
            STEP_AUTOSTART -> l.isBlank() || l.contains("家庭守护") || l.contains("自启动") || l.contains("自动启动") || l.contains("后台")
            STEP_EXACT_ALARM -> l.isBlank() || l.contains("闹钟") || l.contains("定时") || l.contains("允许") || l.contains("家庭守护") || l.contains("exact") || l.contains("alarm")
            STEP_BG_POPUP -> l.contains("后台弹出") || l.contains("后台启动") || l.contains("悬浮") || l.contains("家庭守护")
            STEP_BATTERY -> l.isBlank() || l.contains("电池") || l.contains("省电") || l.contains("后台") || l.contains("家庭守护") || l.contains("allow")
            STEP_APP_PERMISSIONS -> {
                val permKeys = listOf(
                    "相机", "摄像头", "麦克风", "录音", "位置", "定位", "电话", "通讯录", "联系人", "通知",
                    "短信", "彩信", "存储", "文件", "照片", "视频", "媒体", "日历", "传感器", "附近设备", "蓝牙",
                    "身体活动", "camera", "microphone", "mic", "location", "phone", "contact", "notif", "sms",
                    "storage", "photo", "video", "media", "calendar", "sensor", "nearby", "allow", "允许"
                )
                l.isBlank() || permKeys.any { l.contains(it) }
            }
            else -> false
        }
    }

    /** Whether the current step should advance: hard timeout reached, or idle with no progress for 3s after minimum dwell. */
    fun shouldAdvanceStep(elapsedMs: Long, sinceLastProgressMs: Long, timeoutMs: Long = 7000L, idleMs: Long = 3000L): Boolean {
        if (elapsedMs >= timeoutMs) return true
        return elapsedMs >= 3500L && sinceLastProgressMs >= idleMs
    }
}
