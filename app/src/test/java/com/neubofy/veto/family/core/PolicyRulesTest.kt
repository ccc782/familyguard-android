package com.neubofy.veto.family.core

import org.junit.Assert.*
import org.junit.Test

class PolicyRulesTest {
    @Test
    fun trustedWifiNeverAutoLearnedWhenLostOrLocked() {
        assertTrue(PolicyRules.shouldLearnTrustedWifi(isLocked = false, guardActive = false))
        assertFalse(PolicyRules.shouldLearnTrustedWifi(isLocked = true, guardActive = true))
        assertFalse(PolicyRules.shouldLearnTrustedWifi(isLocked = false, guardActive = true))
        assertFalse(PolicyRules.shouldLearnTrustedWifi(isLocked = true, guardActive = false))
    }

    @Test
    fun simpleWizardCompletionLogic() {
        assertFalse(PolicyRules.isBasicOnboardingComplete(false, true, true))
        assertFalse(PolicyRules.isBasicOnboardingComplete(true, false, true))
        assertFalse(PolicyRules.isBasicOnboardingComplete(true, true, false))
        assertTrue(PolicyRules.isBasicOnboardingComplete(true, true, true))
    }
}
