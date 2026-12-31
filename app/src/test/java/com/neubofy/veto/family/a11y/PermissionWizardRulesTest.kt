package com.neubofy.veto.family.a11y

import org.junit.Assert.*
import org.junit.Test

class PermissionWizardRulesTest {

    @Test
    fun chooseButtonToClick_prioritizesPositiveAndNeverPicksForbidden() {
        assertEquals("允许", PermissionWizardRules.chooseButtonToClick(listOf("取消", "拒绝", "允许")))
        assertEquals("允许", PermissionWizardRules.chooseButtonToClick(listOf("确定", "允许")))
        assertEquals("激活", PermissionWizardRules.chooseButtonToClick(listOf("取消", "激活", "不允许")))
        assertNull(PermissionWizardRules.chooseButtonToClick(listOf("取消", "拒绝", "不允许")))
        assertNull(PermissionWizardRules.chooseButtonToClick(listOf("稍后", "暂不", "取消")))
        assertNull(PermissionWizardRules.chooseButtonToClick(emptyList()))
    }

    @Test
    fun legacySignaturesRemainCompatible() {
        assertFalse(PermissionWizardRules.isPositiveLabel("取消"))
        assertFalse(PermissionWizardRules.isPositiveLabel("不允许"))
        assertTrue(PermissionWizardRules.isPositiveLabel("激活"))
        assertTrue(PermissionWizardRules.isPositiveLabel("允许"))
        assertTrue(PermissionWizardRules.isForbiddenLabel("取消"))
        assertTrue(PermissionWizardRules.isForbiddenLabel("拒绝"))
        assertFalse(PermissionWizardRules.isForbiddenLabel("允许"))

        assertTrue(PermissionWizardRules.shouldHandleWindow("com.android.permissioncontroller", true, "com.neubofy.veto"))
        assertTrue(PermissionWizardRules.shouldHandleWindow("com.vivo.permissionmanager", true, "com.neubofy.veto"))
        assertFalse(PermissionWizardRules.shouldHandleWindow("com.neubofy.veto", true, "com.neubofy.veto"))
        assertFalse(PermissionWizardRules.shouldHandleWindow("com.android.settings", false, "com.neubofy.veto"))
    }

    @Test
    fun shouldToggleSwitch_neverTogglesInsideDialogs() {
        val allSteps = listOf(
            PermissionWizardRules.STEP_DND,
            PermissionWizardRules.STEP_OVERLAY,
            PermissionWizardRules.STEP_APP_PERMISSIONS,
            PermissionWizardRules.STEP_AUTOSTART,
            PermissionWizardRules.STEP_BATTERY
        )
        for (s in allSteps) {
            assertFalse(PermissionWizardRules.shouldToggleSwitch(s, inDialog = true, label = "允许"))
            assertFalse(PermissionWizardRules.shouldToggleSwitch(s, inDialog = true, label = ""))
        }
    }

    @Test
    fun shouldToggleSwitch_allowsPermissionAndFeatureSwitchesOnSwitchPages() {
        // Notification permission must be turned ON
        assertTrue(PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_APP_PERMISSIONS, false, "通知"))
        assertTrue(PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_APP_PERMISSIONS, false, "允许通知"))
        for (perm in listOf("相机", "麦克风", "位置信息", "电话", "通讯录", "存储", "照片")) {
            assertTrue("expected switch allowed for $perm", PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_APP_PERMISSIONS, false, perm))
        }
        assertTrue(PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_OVERLAY, false, "允许显示在其他应用上层"))
        assertTrue(PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_DND, false, "允许勿扰"))
        assertTrue(PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_AUTOSTART, false, "家庭守护"))
    }

    @Test
    fun shouldToggleSwitch_blocksDangerousDestructiveAndNegativeLabels() {
        for (bad in listOf("删除", "卸载", "卸载应用", "删除应用", "清除数据", "清除", "停用", "关闭", "撤销激活", "强行停止", "uninstall", "delete")) {
            assertFalse("must never toggle dangerous label: $bad", PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_APP_PERMISSIONS, false, bad))
            assertFalse("must never toggle dangerous label on autostart: $bad", PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_AUTOSTART, false, bad))
        }
        for (neg in listOf("不允许", "拒绝", "禁止", "取消", "不激活", "不允许通知")) {
            assertFalse("must never toggle negative label: $neg", PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_APP_PERMISSIONS, false, neg))
            assertFalse("must never toggle negative label on overlay: $neg", PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_OVERLAY, false, neg))
        }
    }

    @Test
    fun shouldToggleSwitch_rejectsNonSwitchStepTypes() {
        assertFalse(PermissionWizardRules.shouldToggleSwitch(PermissionWizardRules.STEP_DEVICE_ADMIN, false, "激活"))
        assertFalse(PermissionWizardRules.shouldToggleSwitch("unknown_step", false, "允许"))
    }

    @Test
    fun dialogAndAppRowClassifiersArePureAndAccurate() {
        assertTrue(PermissionWizardRules.isDialogClassName("android.app.AlertDialog"))
        assertTrue(PermissionWizardRules.isDialogClassName("android.app.Dialog"))
        assertTrue(PermissionWizardRules.isDialogClassName("androidx.appcompat.app.AlertDialog"))
        assertFalse(PermissionWizardRules.isDialogClassName("android.widget.FrameLayout"))
        assertFalse(PermissionWizardRules.isDialogClassName("androidx.recyclerview.widget.RecyclerView"))
        assertFalse(PermissionWizardRules.isDialogClassName(null))

        assertTrue(PermissionWizardRules.isAppRowLabel("家庭守护"))
        assertTrue(PermissionWizardRules.isAppRowLabel("家庭守护 · 正在运行"))
        assertFalse(PermissionWizardRules.isAppRowLabel("其他应用"))
        assertFalse(PermissionWizardRules.isAppRowLabel(""))
        assertFalse(PermissionWizardRules.isAppRowLabel(null))
    }

    @Test
    fun shouldAdvanceStep_onlyOnTimeoutOrIdleAfterMinimumDwell() {
        // Hard timeout reached -> advance regardless of recent progress
        assertTrue(PermissionWizardRules.shouldAdvanceStep(elapsedMs = 7000L, sinceLastProgressMs = 100L, timeoutMs = 6500L))
        // Minimum dwell reached and no progress for >= 3s -> advance
        assertTrue(PermissionWizardRules.shouldAdvanceStep(6000L, 3200L))
        // Still making progress -> stay on step
        assertFalse(PermissionWizardRules.shouldAdvanceStep(5000L, 1000L))
        // Too early even if idle for 3s (page just launched and needs time to render)
        assertFalse(PermissionWizardRules.shouldAdvanceStep(3000L, 3000L))
    }

    @Test
    fun wizardForeignWindowClassifier_doesNotKillOnMiuiPermissionDialogsButKillsWechat() {
        val myPkg = "com.neubofy.veto"
        assertFalse(PermissionWizardRules.isForeignAppWindowForWizard("com.lbe.security.miui", myPkg))
        assertFalse(PermissionWizardRules.isForeignAppWindowForWizard("com.miui.securitycenter", myPkg))
        assertFalse(PermissionWizardRules.isForeignAppWindowForWizard("com.android.packageinstaller", myPkg))
        assertFalse(PermissionWizardRules.isForeignAppWindowForWizard("com.miui.home", myPkg))
        assertFalse(PermissionWizardRules.isForeignAppWindowForWizard(myPkg, myPkg))
        assertTrue(PermissionWizardRules.isForeignAppWindowForWizard("com.tencent.mm", myPkg))
        assertTrue(PermissionWizardRules.isForeignAppWindowForWizard("com.eg.android.AlipayGphone", myPkg))

        assertTrue(PermissionWizardRules.isPermissionGrantWindow("com.android.permissioncontroller", "com.android.permissioncontroller.permission.ui.GrantPermissionsActivity"))
        assertTrue(PermissionWizardRules.isPermissionGrantWindow("com.lbe.security.miui", "com.lbe.security.miui.permmgr.PermissionRequestActivity"))
    }
}
