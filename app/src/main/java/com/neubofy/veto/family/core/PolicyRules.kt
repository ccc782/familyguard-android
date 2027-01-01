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
