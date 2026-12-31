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
