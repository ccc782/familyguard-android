/*
 * FamilyGuard Phase 1 - 九大类权限策略纯 JVM 单元测试
 * License: GNU General Public License v3.0 (GPL-3.0)
 */
package com.neubofy.veto.family.permissions

import org.junit.Assert.*
import org.junit.Test

class PermissionPolicyEngineTest {

    @Test
    fun categoryOrderAndCountAreNine() {
        val ordered = PermissionCategory.ordered
        assertEquals(9, ordered.size)
        assertEquals(PermissionCategory.ACCESSIBILITY, ordered.first())
        assertEquals(PermissionCategory.MIUI_BG_POPUP, ordered.last())
    }

    @Test
    fun backgroundLocationStrictTwoStageByVersion() {
        // Android 7.0～9 (API 24-28)：无后台定位权限概念
        for (sdk in listOf(24, 25, 26, 27, 28)) {
            assertFalse(PermissionPolicyEngine.needsBackgroundLocationPermission(sdk))
            assertEquals(RequestKind.NONE, PermissionPolicyEngine.locationNextAction(sdk, true, false))
        }
        // Android 10 (API 29)：先前台，前台授予后才允许单独申请后台
        assertEquals(RequestKind.RUNTIME_PERMISSION, PermissionPolicyEngine.locationNextAction(29, false, false))
        assertEquals(RequestKind.RUNTIME_PERMISSION, PermissionPolicyEngine.locationNextAction(29, true, false))
        assertEquals(RequestKind.NONE, PermissionPolicyEngine.locationNextAction(29, true, true))

        // Android 11+ (API 30+)：严格分阶段，前台未授予时后台 nextAction 只给前台，绝不跳后台
        for (sdk in listOf(30, 31, 33, 34, 36)) {
            assertTrue(PermissionPolicyEngine.needsBackgroundLocationPermission(sdk))
            // 前台未授予时，通过 PermissionCatalog 策略组合确保仅申请前台权限集合
            assertEquals(RequestKind.RUNTIME_PERMISSION, PermissionPolicyEngine.locationNextAction(sdk, false, false))
            assertEquals(RequestKind.NONE, PermissionPolicyEngine.locationNextAction(sdk, true, true))
        }
    }

    @Test
    fun notificationRuntimeVsMasterSwitchAndRevocation() {
        // API < 33 无运行时权限，但系统总开关关闭（撤销）时必须识别为需跳通知设置页
        assertEquals(RequestKind.NOTIFY_SETTINGS, PermissionPolicyEngine.notificationNextAction(32, false, true))
        assertEquals(RequestKind.NONE, PermissionPolicyEngine.notificationNextAction(32, true, true))
        // API 33+ 需要运行时权限且总开关开启才算通过；总开关被关也需处理
        assertTrue(PermissionPolicyEngine.needsPostNotificationsRuntime(33))
        assertFalse(PermissionPolicyEngine.needsPostNotificationsRuntime(32))
        assertEquals(RequestKind.RUNTIME_PERMISSION, PermissionPolicyEngine.notificationNextAction(33, true, false))
        assertEquals(RequestKind.RUNTIME_PERMISSION, PermissionPolicyEngine.notificationNextAction(34, false, true))
        assertEquals(RequestKind.NONE, PermissionPolicyEngine.notificationNextAction(36, true, true))
    }

    @Test
    fun bluetoothAndExactAlarmVersionGates() {
        assertFalse(PermissionPolicyEngine.needsBluetoothRuntimePermission(30))
        assertTrue(PermissionPolicyEngine.needsBluetoothRuntimePermission(31))
        assertEquals(RequestKind.NONE, PermissionPolicyEngine.bluetoothNextAction(30, false, false))
        assertEquals(RequestKind.RUNTIME_PERMISSION, PermissionPolicyEngine.bluetoothNextAction(31, false, true))
        assertEquals(RequestKind.RUNTIME_PERMISSION, PermissionPolicyEngine.bluetoothNextAction(34, true, false))
        assertEquals(RequestKind.NONE, PermissionPolicyEngine.bluetoothNextAction(36, true, true))

        assertEquals(GrantState.NOT_APPLICABLE, PermissionPolicyEngine.exactAlarmState(30, false))
        assertTrue(PermissionPolicyEngine.exactAlarmState(30, false).countsAsReady)
        assertEquals(GrantState.DENIED, PermissionPolicyEngine.exactAlarmState(31, false))
        assertEquals(GrantState.GRANTED, PermissionPolicyEngine.exactAlarmState(34, true))
    }

    @Test
    fun vendorStrategiesMatchChinaRomsAndUnknownHandled() {
        assertEquals("xiaomi", PermissionPolicyEngine.vendorBrandKey("Xiaomi"))
        assertEquals("xiaomi", PermissionPolicyEngine.vendorBrandKey("Redmi"))
        assertTrue(PermissionPolicyEngine.supportsMiuiBgPopup("Redmi"))
        assertFalse(PermissionPolicyEngine.supportsMiuiBgPopup("OPPO"))
        assertEquals("oppo", PermissionPolicyEngine.vendorBrandKey("realme"))
        assertEquals("oppo", PermissionPolicyEngine.vendorBrandKey("OPPO"))
        assertEquals("vivo", PermissionPolicyEngine.vendorBrandKey("vivo"))
        assertEquals("huawei", PermissionPolicyEngine.vendorBrandKey("HUAWEI"))
        assertEquals("huawei", PermissionPolicyEngine.vendorBrandKey("HONOR"))
        assertEquals("samsung", PermissionPolicyEngine.vendorBrandKey("samsung"))
        assertTrue(PermissionPolicyEngine.supportsAutostartStrategy("samsung"))
        assertEquals("other", PermissionPolicyEngine.vendorBrandKey("Google"))
        assertFalse(PermissionPolicyEngine.supportsAutostartStrategy("Google"))
    }

    @Test
    fun aggregationAndRevocationUpdatesReadiness() {
        val cat = PermissionCategory.OVERLAY
        val g = SubPermissionState("o", "悬浮窗", GrantState.GRANTED)
        val d = SubPermissionState("o", "悬浮窗", GrantState.DENIED, requestKind = RequestKind.SYSTEM_SETTING)
        val na = SubPermissionState("na", "不适用", GrantState.NOT_APPLICABLE)

        assertEquals(GrantState.GRANTED, PermissionPolicyEngine.aggregateCategory(cat, listOf(g)).overall)
        // 用户撤销权限后，同一类别聚合结果变为 DENIED，并暴露 nextSub 供手动重新开启
        val revoked = PermissionPolicyEngine.aggregateCategory(cat, listOf(d))
        assertEquals(GrantState.DENIED, revoked.overall)
        assertNotNull(revoked.nextSub)
        assertEquals(RequestKind.SYSTEM_SETTING, revoked.nextSub!!.requestKind)
        assertEquals(GrantState.NOT_APPLICABLE, PermissionPolicyEngine.aggregateCategory(PermissionCategory.EXACT_ALARM, listOf(na)).overall)

        val readyState = PermissionPolicyEngine.aggregateCategory(cat, listOf(g))
        val allOk = listOf(readyState) + (1 until 9).map { naCat(it) }
        val (r1, t1) = PermissionPolicyEngine.computeReadyStats(allOk)
        assertEquals(t1, r1)
        val afterRevoke = listOf(revoked) + (1 until 9).map { naCat(it) }
        val (r2, _) = PermissionPolicyEngine.computeReadyStats(afterRevoke)
        assertTrue(r2 < r1)
    }

    private fun naCat(order: Int): CategoryPermissionState {
        val cat = PermissionCategory.ordered[order]
        return CategoryPermissionState(cat, GrantState.NOT_APPLICABLE, emptyList(), null)
    }
}
