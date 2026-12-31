package com.neubofy.veto.family.core

import com.neubofy.veto.family.a11y.PermissionWizardRules
import com.neubofy.veto.family.pair.FaceToFacePolicy
import org.junit.Assert.*
import org.junit.Test

class PairAndWizardTest {

    @Test
    fun shortCodeAndPasteNormalizationWork() {
        val code = FaceToFacePolicy.shortDeviceCode("abc123", "pubkeybase64")
        assertTrue(code.matches(Regex("[A-Z2-9]{4}-[A-Z2-9]{4}")))
        assertTrue(FaceToFacePolicy.isCodeMatch(" " + code.lowercase().replace("-", " ") + "\n", code))
        assertFalse(FaceToFacePolicy.isCodeMatch("XXXX-XXXX", code))
    }

    @Test
    fun threeFactors_allPass_onlyWhenBluetoothPassAndBothCodesMatch() {
        val rOk = FaceToFacePolicy.evaluate("8866", "8866", true, "ABCD-EFGH", "abcd efgh", "XYZ1-2345", "XYZ1-2345")
        assertTrue(rOk.first)
        // Missing bluetooth
        assertFalse(FaceToFacePolicy.evaluate("8866", "8866", false, "ABCD-EFGH", "ABCD-EFGH", "XYZ1-2345", "XYZ1-2345").first)
        // Wrong passcode
        val rPass = FaceToFacePolicy.evaluate("8866", "9999", true, "ABCD-EFGH", "ABCD-EFGH", "XYZ1-2345", "XYZ1-2345")
        assertFalse(rPass.first)
        assertTrue(rPass.second.contains("口令不一致"))
        // Peer entered wrong my code
        val rCode = FaceToFacePolicy.evaluate("8866", "8866", true, "ABCD-EFGH", "ABCD-EFGH", "BAD1-CODE", "XYZ1-2345")
        assertFalse(rCode.first)
        assertTrue(rCode.second.contains("对方填"))
    }

    @Test
    fun permissionWizardRules_neverClickCancelAndPickAllow() {
        assertEquals("允许", PermissionWizardRules.chooseButtonToClick(listOf("取消", "拒绝", "允许")))
        assertNull(PermissionWizardRules.chooseButtonToClick(listOf("取消", "拒绝")))
        assertFalse(PermissionWizardRules.isPositiveLabel("取消"))
        assertTrue(PermissionWizardRules.isPositiveLabel("激活"))
        assertTrue(PermissionWizardRules.shouldHandleWindow("com.android.permissioncontroller", true, "com.neubofy.veto"))
        assertFalse(PermissionWizardRules.shouldHandleWindow("com.neubofy.veto", true, "com.neubofy.veto"))
        assertFalse(PermissionWizardRules.shouldHandleWindow("com.android.settings", false, "com.neubofy.veto"))
    }
}
