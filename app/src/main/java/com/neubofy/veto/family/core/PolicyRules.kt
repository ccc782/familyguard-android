package com.neubofy.veto.family.core

/** Pure policy predicates that are unit-testable without Android runtime. */
object PolicyRules {
    /**
     * Wi-Fi networks are auto-learned into the trusted list ONLY during normal (non-lost) use.
     * Once the phone is locked or in guard mode, NEVER auto-trust a new Wi-Fi (e.g. thief's home Wi-Fi).
     */
    fun shouldLearnTrustedWifi(isLocked: Boolean, guardActive: Boolean): Boolean =
        !isLocked && !guardActive

    /** Steps 1 (core perms), 2 (passcode set), 3 (in family) define whether simple wizard is complete. */
    fun isBasicOnboardingComplete(corePermissionsGranted: Boolean, passcodeSet: Boolean, inFamily: Boolean): Boolean =
        corePermissionsGranted && passcodeSet && inFamily
}

/**
 * 统一 Lock Engine 纯策略：Lock Task 白名单与特性位计算。
 * 参考 FreeKiosk（MIT，Copyright (c) 2025 Rushb）的成熟实现并适配到 FamilyGuard：
 * 保留「紧急拨号器加入白名单」这一救援设计，锁机绝不屏蔽紧急呼叫；
 * 保留「API 28 才有 setLockTaskFeatures」的版本边界，低版本不得调用。
 * 本对象不 import 任何 Android 类，常量值与 DevicePolicyManager 保持一致，便于 JVM 单测。
 */
object LockTaskPolicy {
    const val FLAG_GLOBAL_ACTIONS = 0x1
    const val FLAG_SYSTEM_INFO = 0x2
    const val FLAG_NOTIFICATIONS = 0x4
    const val FLAG_HOME = 0x8
    const val FLAG_KEYGUARD = 0x10
    const val FLAG_BLOCK_ACTIVITY_START_IN_TASK = 0x20

    /** setLockTaskFeatures 从 Android 9 / API 28 起才有，低版本调用会 NoSuchMethodError。 */
    const val MIN_SDK_LOCK_TASK_FEATURES = 28

    /** 紧急救援入口候选包名（按常见 ROM 排序，只有真实存在的包才加入白名单）。 */
    val EMERGENCY_DIALER_CANDIDATES: List<String> = listOf(
        "com.android.phone",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.android.emergency",
        "com.android.server.telecom",
        "com.samsung.android.dialer",
        "com.miui.phone"
    )

    /**
     * 计算 Lock Task 特性位。
     * @param blockPowerMenu true 时不含 GLOBAL_ACTIONS，长按电源不弹关机/重启菜单
     * @param allowKeyguard true 时保留 KEYGUARD，熄屏后系统 PIN 仍生效（系统锁屏兜底）
     */
    fun featureFlags(
        sdk: Int,
        blockPowerMenu: Boolean,
        allowKeyguard: Boolean,
        allowNotifications: Boolean = false,
        allowSystemInfo: Boolean = false
    ): Int {
        if (sdk < MIN_SDK_LOCK_TASK_FEATURES) return 0
        var flags = 0
        if (!blockPowerMenu) flags = flags or FLAG_GLOBAL_ACTIONS
        if (allowNotifications) flags = flags or FLAG_NOTIFICATIONS or FLAG_HOME
        if (allowSystemInfo) flags = flags or FLAG_SYSTEM_INFO
        if (allowKeyguard) flags = flags or FLAG_KEYGUARD
        return flags
    }

    /** 白名单必须显式包含本包，否则 startLockTask 直接失败；去重并保持顺序。 */
    fun whitelist(ownPackage: String, emergencyDialers: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        if (ownPackage.isNotBlank()) out.add(ownPackage)
        for (p in emergencyDialers) if (p.isNotBlank()) out.add(p)
        return out.toList()
    }

    /** 是否需要禁用系统 Keyguard：只有保留 KEYGUARD 特性时才不禁用。 */
    fun shouldDisableKeyguard(flags: Int): Boolean = (flags and FLAG_KEYGUARD) == 0
}

object LockPolicyRules {
    fun level(isDo: Boolean, adminActive: Boolean): String =
        when {
            isDo -> "DO"
            adminActive -> "DA_ONLY"
            else -> "NONE"
        }

    fun labelForLevel(level: String): String = when (level) {
        "DO" -> "设备所有者（DO）：支持 Lock Task 锁定任务模式防退出，可限制 HOME 与最近任务"
        "DA_ONLY" -> "仅设备管理员：仅能以 lockNow 系统锁屏兜底，不能禁止 HOME 或最近任务，非真正防退出"
        else -> "无设备管理锁机能力：无法调用系统锁定，仅能通过页面重拉有限防护"
    }

    fun shouldRedirectActivity(isLocked: Boolean, isLockActivity: Boolean): Boolean =
        isLocked && !isLockActivity
}
