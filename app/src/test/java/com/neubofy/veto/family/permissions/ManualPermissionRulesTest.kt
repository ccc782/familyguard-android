package com.neubofy.veto.family.permissions

import org.junit.Assert.*
import org.junit.Test

class ManualPermissionRulesTest {
    private fun sub(state: GrantState, key: String = "k") = SubPermissionState(key, key, state)

    @Test
    fun manual_confirm_record_lifecycle() {
        assertEquals(RequestKind.MANUAL_CONFIRM_RESET, RequestKind.values().last())
        val init = ManualConfirmRecord()
        assertFalse(ManualPermissionRules.isConfirmed(init))

        val visited = ManualPermissionRules.onVisited(init, 1000L)
        assertEquals(1000L, visited.lastVisitedMs)
        assertEquals(0L, visited.confirmedAtMs)
        assertFalse(ManualPermissionRules.isConfirmed(visited))

        val confirmed = ManualPermissionRules.onConfirmed(visited, 2000L)
        assertEquals(1000L, confirmed.lastVisitedMs)
        assertEquals(2000L, confirmed.confirmedAtMs)
        assertTrue(ManualPermissionRules.isConfirmed(confirmed))
        // 同一时间戳再次访问仍视为已确认，晚于确认时间则失效需重新确认
        assertTrue(ManualPermissionRules.isConfirmed(ManualPermissionRules.onVisited(confirmed, 2000L)))
        val revisit = ManualPermissionRules.onVisited(confirmed, 2001L)
        assertFalse(ManualPermissionRules.isConfirmed(revisit))
        assertTrue(ManualPermissionRules.isConfirmed(ManualPermissionRules.onConfirmed(revisit, 2002L)))

        val reset = ManualPermissionRules.onReset()
        assertEquals(ManualConfirmRecord(0L, 0L), reset)
    }

    @Test
    fun aggregate_distinguishes_manual_confirmed_from_granted() {
        val cat = PermissionCategory.VENDOR_AUTOSTART
        val g = sub(GrantState.GRANTED)
        val m = sub(GrantState.MANUAL_CONFIRMED)
        val na = sub(GrantState.NOT_APPLICABLE)

        // 纯系统检测就绪仍为 GRANTED
        assertEquals(GrantState.GRANTED, PermissionPolicyEngine.aggregateCategory(cat, listOf(g, g)).overall)
        // 含手动确认就绪则汇总为 MANUAL_CONFIRMED，且仍计入就绪
        val manual = PermissionPolicyEngine.aggregateCategory(cat, listOf(g, m))
        assertEquals(GrantState.MANUAL_CONFIRMED, manual.overall)
        assertTrue(manual.overall.countsAsReady)
        // 不适用子项不进分母
        assertEquals(GrantState.GRANTED, PermissionPolicyEngine.aggregateCategory(cat, listOf(g, na)).overall)
        assertEquals(GrantState.NOT_APPLICABLE, PermissionPolicyEngine.aggregateCategory(cat, listOf(na)).overall)
    }

    @Test
    fun aggregate_and_breakdown() {
        val g = sub(GrantState.GRANTED)
        val m = sub(GrantState.MANUAL_CONFIRMED)
        val na = sub(GrantState.NOT_APPLICABLE)

        val granted = PermissionPolicyEngine.aggregateCategory(PermissionCategory.RUNTIME_BASIC, listOf(g, g))
        val manual = PermissionPolicyEngine.aggregateCategory(PermissionCategory.MIUI_BG_POPUP, listOf(m))
        val notApplicable = PermissionPolicyEngine.aggregateCategory(PermissionCategory.DND, listOf(na))

        val stats = PermissionPolicyEngine.computeReadyStats(listOf(granted, manual, notApplicable))
        assertEquals(2, stats.first)
        assertEquals(2, stats.second)

        val bd = PermissionPolicyEngine.computeReadyBreakdown(listOf(granted, manual, notApplicable))
        assertEquals(1, bd.first)   // 系统检测就绪
        assertEquals(1, bd.second)  // 手动确认就绪
        assertEquals(2, bd.third)   // 适用类别总数
        assertTrue(bd.first + bd.second <= bd.third)
    }

    @Test
    fun pending_manual_confirm_is_not_ready() {
        val cat = PermissionCategory.VENDOR_AUTOSTART
        val pending = sub(GrantState.MANUAL_CONFIRM_NEEDED)
        val state = PermissionPolicyEngine.aggregateCategory(cat, listOf(pending))
        assertEquals(GrantState.MANUAL_CONFIRM_NEEDED, state.overall)
        assertFalse(state.overall.countsAsReady)
        val stats = PermissionPolicyEngine.computeReadyStats(listOf(state))
        assertEquals(0, stats.first)
        assertEquals(1, stats.second)
    }
}
