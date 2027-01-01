package com.neubofy.veto.family.core

import org.junit.Assert.*
import org.junit.Test

class LockTaskPolicyTest {
    @Test
    fun api28_gate_blocks_older_versions() {
        // setLockTaskFeatures 自 API 28 起才有；27 及以下必须返回 0 表示不调用，避免 NoSuchMethodError
        assertEquals(28, LockTaskPolicy.MIN_SDK_LOCK_TASK_FEATURES)
        assertEquals(0, LockTaskPolicy.featureFlags(24, blockPowerMenu = true, allowKeyguard = false))
        assertEquals(0, LockTaskPolicy.featureFlags(27, blockPowerMenu = false, allowKeyguard = true))
    }

    @Test
    fun blocking_power_menu_drops_global_actions() {
        val blocked = LockTaskPolicy.featureFlags(33, blockPowerMenu = true, allowKeyguard = false)
        assertEquals(0, blocked and LockTaskPolicy.FLAG_GLOBAL_ACTIONS)
        val allowed = LockTaskPolicy.featureFlags(33, blockPowerMenu = false, allowKeyguard = false)
        assertEquals(LockTaskPolicy.FLAG_GLOBAL_ACTIONS, allowed and LockTaskPolicy.FLAG_GLOBAL_ACTIONS)
    }

    @Test
    fun keyguard_feature_is_opt_in_only() {
        val noKeyguard = LockTaskPolicy.featureFlags(33, blockPowerMenu = true, allowKeyguard = false)
        assertFalse(LockTaskPolicy.shouldDisableKeyguard(noKeyguard).not())
        assertTrue(LockTaskPolicy.shouldDisableKeyguard(noKeyguard))

        val withKeyguard = LockTaskPolicy.featureFlags(33, blockPowerMenu = true, allowKeyguard = true)
        assertEquals(LockTaskPolicy.FLAG_KEYGUARD, withKeyguard and LockTaskPolicy.FLAG_KEYGUARD)
        assertFalse(LockTaskPolicy.shouldDisableKeyguard(withKeyguard))
    }

    @Test
    fun notifications_require_home_feature() {
        // Android 规定启用 NOTIFICATIONS 时必须同时给 HOME，否则系统会抛异常
        val flags = LockTaskPolicy.featureFlags(
            33, blockPowerMenu = true, allowKeyguard = false,
            allowNotifications = true, allowSystemInfo = true
        )
        assertEquals(LockTaskPolicy.FLAG_NOTIFICATIONS, flags and LockTaskPolicy.FLAG_NOTIFICATIONS)
        assertEquals(LockTaskPolicy.FLAG_HOME, flags and LockTaskPolicy.FLAG_HOME)
        assertEquals(LockTaskPolicy.FLAG_SYSTEM_INFO, flags and LockTaskPolicy.FLAG_SYSTEM_INFO)
    }

    @Test
    fun whitelist_keeps_own_package_first_and_dedups() {
        val list = LockTaskPolicy.whitelist("com.neubofy.veto", listOf("com.android.phone", "com.android.phone"))
        assertEquals(listOf("com.neubofy.veto", "com.android.phone"), list)
        // 空包名不得混入白名单
        assertEquals(emptyList<String>(), LockTaskPolicy.whitelist("", listOf("", " ")))
    }

    @Test
    fun emergency_dialer_candidates_present() {
        // 安全红线：锁机必须保留紧急呼叫入口，候选表不能为空且包含主流拨号器
        assertTrue(LockTaskPolicy.EMERGENCY_DIALER_CANDIDATES.isNotEmpty())
        assertTrue(LockTaskPolicy.EMERGENCY_DIALER_CANDIDATES.contains("com.android.phone"))
        assertTrue(LockTaskPolicy.EMERGENCY_DIALER_CANDIDATES.none { it.isBlank() })
    }
}
