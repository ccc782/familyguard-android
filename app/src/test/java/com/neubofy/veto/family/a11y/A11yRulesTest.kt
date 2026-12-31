package com.neubofy.veto.family.a11y

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class A11yRulesTest {
    private val myPkg = "com.neubofy.veto"
    private val t0 = 1_800_000_000_000L

    @Before
    fun setUp() {
        A11yRules.resetDebounceForTest()
    }

    private fun input(
        pkg: String,
        cls: String = "android.app.Dialog",
        texts: List<String> = emptyList(),
        isLocked: Boolean = false,
        guardActive: Boolean = false,
        keyguardLocked: Boolean = false,
        eventType: Int = A11yRules.EVT_WINDOW_STATE_CHANGED,
        nowMs: Long = t0
    ) = A11yRules.Input(eventType, pkg, cls, texts, isLocked, guardActive, keyguardLocked, myPkg, nowMs)

    @Test
    fun neverReactsToOwnPackage_evenWithMatchingTexts() {
        val face = A11yRules.decide(input(myPkg, texts = listOf("人脸识别失败"), keyguardLocked = true, isLocked = true), 0L)
        assertEquals(A11yRules.Action.NONE, face)
        val power = A11yRules.decide(input(myPkg, texts = listOf("关机"), isLocked = true), 0L)
        assertEquals(A11yRules.Action.NONE, power)
    }

    @Test
    fun faceFailure_triggersOnlyOnKeyguardSystemUi_andRespectsDebounce() {
        val i = input("com.android.systemui", "android.widget.TextView", listOf("无法识别人脸"), keyguardLocked = true, eventType = A11yRules.EVT_WINDOW_CONTENT_CHANGED)
        assertEquals(A11yRules.Action.FACE_FAIL_FORENSICS, A11yRules.decide(i, 0L))
        // Immediate repeat suppressed by 10s debounce
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(i.copy(nowMs = t0 + 3000L), 0L))
        // After 10s a subsequent failure can trigger again
        assertEquals(A11yRules.Action.FACE_FAIL_FORENSICS, A11yRules.decide(i.copy(nowMs = t0 + 10_500L), 0L))

        // When keyguard is NOT locked (e.g. camera app error message), must NOT trigger face fail
        A11yRules.resetDebounceForTest()
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(i.copy(keyguardLocked = false), 0L))
    }

    @Test
    fun faceFailure_ignoresSuccessOrInProgressTexts() {
        assertFalse(A11yRules.isFaceFailureText(listOf("人脸添加成功", "正在识别人脸，请稍候")))
        assertTrue(A11yRules.isFaceFailureText(listOf("面容解锁失败，请重试")))
        assertTrue(A11yRules.isFaceFailureText(listOf("Face not recognized")))
    }

    @Test
    fun powerDialog_blockedInLockAndGuard_onlyWhenDialogClass() {
        val lockP = input("com.android.systemui", "com.android.systemui.globalactions.GlobalActionsDialog", listOf("关机", "重新启动"), isLocked = true)
        assertEquals(A11yRules.Action.DISMISS_POWER_DIALOG, A11yRules.decide(lockP, 0L))

        // Ordinary SystemUI toast/notification containing "关机提醒" is NOT dialog -> no bounce
        val notif = input("com.android.systemui", "android.widget.FrameLayout", listOf("定时关机提醒"), guardActive = true)
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(notif, 0L))

        // Daily normal mode: NEVER dismiss user dialogs even if powerGuardAlwaysOn is enabled (zero disruption)
        A11yRules.resetDebounceForTest()
        val daily = input("com.android.systemui", "android.app.AlertDialog", listOf("关机", "重启"), isLocked = false, guardActive = false)
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(daily, 0L, powerGuardAlwaysOn = false))
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(daily, 0L, powerGuardAlwaysOn = true))
    }

    @Test
    fun settingsBounce_strictWhenLocked_selectiveInGuard() {
        val s1 = input("com.android.settings", texts = listOf("设置", "WLAN"), isLocked = true)
        assertEquals(A11yRules.Action.BOUNCE_SETTINGS_TO_LOCK, A11yRules.decide(s1, 0L))

        // Guard mode: harmless settings page not bounced
        val s2 = input("com.android.settings", texts = listOf("WLAN 设置", "亮度"), guardActive = true)
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(s2, 0L))

        // Guard mode (not locked): settings subpages NEVER bounce owner out (only locked mode bounces)
        A11yRules.resetDebounceForTest()
        val s3 = input("com.android.settings", texts = listOf("设备管理器", "家庭守护"), guardActive = true)
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(s3, 0L))

        // Guard mode but content-changed only (not window switch) does not spam settings bounce
        A11yRules.resetDebounceForTest()
        val s4 = s3.copy(eventType = A11yRules.EVT_WINDOW_CONTENT_CHANGED)
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(s4, 0L))
    }

    @Test
    fun shadeCollapse_onlyInFullLockMode() {
        val shade = input("com.android.systemui", "com.android.systemui.shade.NotificationShadeWindowView", listOf("快捷设置"))
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(shade.copy(isLocked = false, guardActive = true), 0L))
        assertEquals(A11yRules.Action.COLLAPSE_SHADE, A11yRules.decide(shade.copy(isLocked = true), 0L))
    }

    @Test
    fun autoGrant_onlyInsideArmedWindowOnPermissionPackages() {
        val p = input("com.android.permissioncontroller", texts = listOf("是否允许使用相机？", "允许"))
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(p, autoGrantArmedUntilMs = t0 - 1000L))
        assertEquals(A11yRules.Action.CLICK_ALLOW, A11yRules.decide(p, autoGrantArmedUntilMs = t0 + 60_000L))

        // Non permission package never clicked even when armed
        A11yRules.resetDebounceForTest()
        val evil = input("com.evil.app", texts = listOf("允许"))
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(evil, autoGrantArmedUntilMs = t0 + 60_000L))
    }
    @Test
    fun colorosOriginosControlCenterPanelsCollapsedWhenLocked() {
        val co = input("com.android.systemui", "com.android.systemui.quicksettings.QuickSettingsWindowView", listOf("飞行模式"), isLocked = true)
        assertEquals(A11yRules.Action.COLLAPSE_SHADE, A11yRules.decide(co, 0L))
        A11yRules.resetDebounceForTest()
        val vi = input("com.android.systemui", "com.android.systemui.controlcenter.ControlCenterWindowView", listOf("关机/重启"), isLocked = true)
        assertEquals(A11yRules.Action.COLLAPSE_SHADE, A11yRules.decide(vi, 0L))
    }

    @Test
    fun englishPowerMenuDetectedAndUnknownLockedSystemPopupKilled() {
        // English power menu caught by expanded keywords in guard mode
        val en = input("com.android.systemui", "android.app.AlertDialog", listOf("Power menu", "Switch off", "Restart"), guardActive = true)
        assertEquals(A11yRules.Action.DISMISS_POWER_DIALOG, A11yRules.decide(en, 0L))

        // ROM custom power popup with non-keyword text: killed in FULL LOCK because it is a systemui popup window
        A11yRules.resetDebounceForTest()
        val custom = input("com.android.systemui", "com.miui.powercenter.ShutdownDialogWindow", listOf("关机选项或自定义文字"))
        assertEquals(A11yRules.Action.DISMISS_POWER_DIALOG, A11yRules.decide(custom.copy(texts = listOf("自定义按钮A"), isLocked = true), 0L))
        // Same custom window in normal daily mode (not locked, not guard) is NOT killed
        A11yRules.resetDebounceForTest()
        assertEquals(A11yRules.Action.NONE, A11yRules.decide(custom, 0L))
    }
}
