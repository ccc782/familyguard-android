package com.neubofy.veto.family.a11y

/**
 * Pure decision logic for FamilyA11yService.
 * Kept free of Android framework classes so rules are unit-testable on JVM.
 *
 * Design principles:
 * 1. Never touch our own package (our lock screen / settings must never self-trigger).
 * 2. Separate daily-use low-noise triggers (only armed auto-grant window) from
 *    lock/guard-mode high-vigilance triggers.
 * 3. Debounce actions so rapid window/content events cannot loop or flood the family.
 */
object A11yRules {

    const val EVT_VIEW_TEXT_CHANGED = 1
    const val EVT_WINDOW_STATE_CHANGED = 32
    const val EVT_WINDOW_CONTENT_CHANGED = 2048

    enum class Action {
        NONE,
        DISMISS_POWER_DIALOG,
        COLLAPSE_SHADE,
        BOUNCE_SETTINGS_TO_LOCK,
        BOUNCE_DANGEROUS_SETTINGS,
        CLICK_ALLOW,
        FACE_FAIL_FORENSICS
    }

    data class Input(
        val eventType: Int,
        val pkg: String?,
        val className: String?,
        val texts: List<String>,
        val isLocked: Boolean,
        val guardActive: Boolean,
        val keyguardLocked: Boolean,
        val myPackage: String,
        val nowMs: Long = System.currentTimeMillis()
    )

    private val settingsPackages = setOf(
        "com.android.settings",
        "com.miui.securitycenter",
        "com.coloros.safecenter",
        "com.coloros.settings",
        "com.vivo.permissionmanager",
        "com.vivo.settings",
        "com.bbk.settings",
        "com.huawei.systemmanager"
    )

    private val permissionPackages = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.miui.securitycenter",
        "com.coloros.safecenter"
    )

    private val powerKeywords = listOf(
        "关机", "重新启动", "重启手机", "重启设备", "关闭设备", "关机选项",
        "power off", "poweroff", "shut down", "shutdown", "switch off", "turn off", "slide to power", "restart phone"
    )

    private val dangerousSettingsKeywords = listOf(
        "设备管理器", "设备管理应用", "设备管理员", "无障碍", "已安装的服务", "已下载的服务",
        "恢复出厂设置", "清除所有数据", "抹掉所有数据", "usb 调试", "usb调试", "应用详情", "强行停止"
    )

    private val faceFailStrong = listOf(
        "无法识别人脸", "未识别人脸", "人脸识别失败", "人脸解锁失败", "面部识别失败",
        "面容解锁失败", "无法识别面部", "人脸不匹配", "没有检测到人脸", "检测不到人脸",
        "face not recognized", "face recognition failed", "couldn't recognize", "face didn't match", "face not match"
    )

    private val allowExactLabels = setOf(
        "允许", "始终允许", "仅在使用中允许", "使用应用时允许", "本次使用允许",
        "开启", "确定", "启用", "allow", "always allow", "allow always",
        "while using the app", "allow all the time", "ok"
    )

    // Debounce timestamps (monotonic-ish wall clock ms, guarded per key)
    private val lastFireMs = HashMap<String, Long>()

    @Synchronized
    private fun cooledDown(key: String, cooldownMs: Long, nowMs: Long): Boolean {
        val last = lastFireMs[key] ?: 0L
        if (nowMs - last < cooldownMs) return false
        lastFireMs[key] = nowMs
        return true
    }

    /** Test helper / reset state. */
    @Synchronized
    fun resetDebounceForTest() = lastFireMs.clear()

    fun isPowerDialog(className: String?, texts: List<String>): Boolean {
        val c = className.orEmpty()
        val looksDialog = c.contains("Dialog", ignoreCase = true) ||
            c.contains("GlobalActions", ignoreCase = true) ||
            c.contains("AlertWindow", ignoreCase = true)
        if (!looksDialog) return false
        val joined = texts.joinToString(" ").lowercase()
        return powerKeywords.any { joined.contains(it.lowercase()) }
    }

    fun isFaceFailureText(texts: List<String>): Boolean {
        for (t in texts) {
            val s = t.trim().lowercase()
            if (s.isBlank()) continue
            // Ignore explicit success/enable states
            if (s.contains("已成功") || s.contains("添加成功") || s.contains("录入成功")) continue
            for (kw in faceFailStrong) {
                if (s.contains(kw.lowercase())) return true
            }
        }
        return false
    }

    fun containsAllowLabel(texts: List<String>): Boolean {
        return texts.any { it.trim().lowercase() in allowExactLabels }
    }

    /**
     * @param autoGrantArmedUntilMs if nowMs < this, clicking "允许/始终允许" on system permission dialogs is armed (setup assistance only).
     * @param powerGuardAlwaysOn dismiss power dialog even outside lock/guard mode when user enabled "日常防软件关机" option.
     */
    @Synchronized
    fun decide(
        input: Input,
        autoGrantArmedUntilMs: Long,
        powerGuardAlwaysOn: Boolean = false
    ): Action {
        val pkg = input.pkg.orEmpty()
        // Hard rule 1: never react to our own app UI
        if (pkg.isBlank() || pkg == input.myPackage) return Action.NONE

        // Hard rule 2: during lock mode, Settings pages are strictly off-limits to non-family
        if (input.isLocked && pkg in settingsPackages) {
            if (cooledDown("bounce_settings", 1500L, input.nowMs)) return Action.BOUNCE_SETTINGS_TO_LOCK
            return Action.NONE
        }

        // High-vigilance guards only in lock or guard (anti-theft) mode
        if (input.isLocked || input.guardActive) {
            // Full lock: collapse notification shade / control center FIRST so its shortcut labels never trigger power-dialog branch
            val clsLow = input.className.orEmpty().lowercase()
            if (input.isLocked && pkg == "com.android.systemui" &&
                (clsLow.contains("notificationshade") || clsLow.contains("notificationpanel") ||
                 clsLow.contains("quicksettings") || clsLow.contains("controlcenter") || clsLow.contains("statusbarwindowview"))
            ) {
                if (cooledDown("shade", 1200L, input.nowMs)) return Action.COLLAPSE_SHADE
            }
            // Software power dialog detection (lock or guard), standard Dialog/Alert matching
            if (pkg == "com.android.systemui" || pkg == "android") {
                if (isPowerDialog(input.className, input.texts)) {
                    if (cooledDown("power_dialog", 1000L, input.nowMs)) return Action.DISMISS_POWER_DIALOG
                }
            }
            // Full lock only: also catch ColorOS non-Dialog power bottom sheet (contains 关机 + 重启 options)
            if (input.isLocked && (pkg == "com.android.systemui" || pkg == "com.coloros.systemui" || pkg == "android") &&
                input.eventType == EVT_WINDOW_STATE_CHANGED && !clsLow.contains("inputmethod")) {
                val joined = input.texts.joinToString(" ").lowercase()
                val hasPowerMenuItems = joined.contains("关机") && (joined.contains("重启") || joined.contains("重新启动"))
                if (hasPowerMenuItems && cooledDown("power_dialog", 1000L, input.nowMs)) {
                    return Action.DISMISS_POWER_DIALOG
                }
            }
            // Full lock strict mode: ANY other system window/dialog popping over our lock screen is dismissed immediately,
            // even if ROM customized button labels (English/custom text) so keywords miss it.
            if (input.isLocked && (pkg == "com.android.systemui" || pkg == "android") &&
                input.eventType == EVT_WINDOW_STATE_CHANGED
            ) {
                val c = input.className.orEmpty()
                val popupLike = c.contains("Dialog", true) || c.contains("Window", true) || c.contains("Power", true) ||
                    c.contains("Popup", true) || c.contains("GlobalActions", true) || c.contains("Alert", true)
                if (popupLike && !c.contains("InputMethod", true)) {
                    if (cooledDown("lock_sysui_any_popup", 1500L, input.nowMs)) return Action.DISMISS_POWER_DIALOG
                }
            }
            // 日常警戒（非挂失锁机）绝不把用户从设置页踢回桌面，避免打不开应用详情/无障碍/手机管家
        }

        // 日常非锁机绝不代按 BACK 关掉用户弹窗（包括含「关机/重启」字样的普通对话框）

        // Face failure tripwire: keyguard is locked & systemui displays explicit face-failure message
        if (input.keyguardLocked && pkg == "com.android.systemui" &&
            (input.eventType == EVT_WINDOW_CONTENT_CHANGED || input.eventType == EVT_VIEW_TEXT_CHANGED || input.eventType == EVT_WINDOW_STATE_CHANGED)
        ) {
            if (isFaceFailureText(input.texts)) {
                if (cooledDown("face_fail", 10_000L, input.nowMs)) return Action.FACE_FAIL_FORENSICS
            }
        }

        // Setup assistance: only inside a user-armed time window (default 90s) and on permission controller packages
        if (input.nowMs < autoGrantArmedUntilMs && pkg in permissionPackages) {
            if (containsAllowLabel(input.texts)) {
                if (cooledDown("auto_allow", 800L, input.nowMs)) return Action.CLICK_ALLOW
            }
        }

        return Action.NONE
    }
}
