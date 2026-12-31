# FamilyGuard Phase 1 — Source Audit and Implementation Plan

Repository: ccc782/familyguard-android  
Baseline: main / v1.0.9  
Working branch: phase1/permission-and-recovery-foundation

## Scope agreed for Phase 1

- Preserve the existing Kotlin Android project and its current product structure.
- Minimum Android version: API 24 (Android 7.0).
- Build a permission center covering exactly the nine categories agreed with the product owner:
  1. Accessibility service (user manually enables it in Android Settings)
  2. Runtime permissions: camera, microphone, foreground/background location, phone-related permissions, notifications, Bluetooth
  3. Battery-optimization exemption
  4. Device Admin (with Device Owner treated as a separate, provisioned/managed-device capability)
  5. Notification Policy Access / Do Not Disturb
  6. Overlay permission
  7. Exact alarms where the Android version and target SDK require it
  8. Manufacturer-specific autostart settings
  9. Xiaomi/Redmi background pop-up permission where supported
- Add the agreed lost-device recovery flow:
  - A preconfigures a dedicated recovery code.
  - Other family members' FamilyGuard apps can display the recovery code.
  - After A recovers the device, A enters that code to submit an unlock request.
  - Any one other family member may approve the request.
- Keep event-trigger rules configurable and undecided; do not hard-code camera/microphone capture as a consequence of a lock command.

## Initial source findings (not a build verification)

1. The manifest declares minSdk/target-related capabilities for many permissions, including location, phone, notifications, camera, microphone, Bluetooth, exact alarms, DND, overlay and battery optimization. It also declares `WRITE_SECURE_SETTINGS`, which is a protected permission and must not be represented as an ordinary user-grantable runtime permission.
2. Permission-related source files are granular, but the reviewed implementation does not yet present the complete nine-category permission model. In particular, manufacturer autostart and Xiaomi/Redmi background pop-up need device/ROM-aware guidance rather than a pretend universal permission API.
3. `FamilyActivity` exposes a “one-click enable/auto-complete” entry that calls `FamilyA11yService.startOneClickPermissions`. The permission flow must be redesigned so AccessibilityService never clicks system permission dialogs or silently grants permissions. Accessibility itself must remain a manual user action in Android Settings.
4. The manifest declares camera and microphone foreground-service types. The family service can promote itself to camera/microphone foreground types. The capture/trigger path needs a dedicated safety review and must not start camera or microphone collection from a remote lock command. Any future sensor feature must be explicit, separately consented, visible to the device user, and independently revocable.
5. `FamilyStore` currently stores a local passcode salt/hash in device-protected preferences and verifies it locally with a failure/lockout gate. This is not the same as the requested dedicated recovery code distributed for display in other members' apps. The recovery code must be a separate credential, not the everyday family passcode.
6. The reviewed lock controller includes DevicePolicyManager operations. Device Admin and Device Owner capabilities must be distinguished: Device Owner-only APIs cannot be assumed to work for a normally installed consumer app or an ordinary Device Admin.
7. Family membership and command protocol code exists, but it needs an end-to-end review for member authorization, signatures, expiry, persistent replay protection, revocation, and approval semantics before the recovery workflow can be trusted.
8. This review is source inspection only. No Android build, emulator test, physical-device test, or end-to-end network security test has been run yet.

## Implementation sequence

### P1-A — Permission foundation
- Introduce a typed model for the nine product-facing permission categories and their individual sub-permissions.
- Separate status detection from navigation/request actions.
- Add API-level guards for Android 7–current, including staged background location, Android 12+ Bluetooth and exact-alarm behavior, and Android 13+ notification permission.
- Add manufacturer-specific help/navigation with an explicit “not supported / user must locate setting manually” state.
- Remove the one-click system-dialog automation path; never auto-click system settings.

### P1-B — Recovery credential and approval workflow
- Design a dedicated recovery credential separate from the local lock/passcode.
- Store only a verifier on A's device/server side; distribute per-member encrypted copies only to explicitly authorized family members if the product requires them to view it.
- Rate-limit verification and invalidate/rotate the code after successful recovery or owner-requested rotation.
- Make A's unlock request authenticated, bound to the locked device and family, expiry-limited and replay-resistant.
- Allow exactly one eligible other family member's approval to satisfy the approval condition; make duplicate approvals idempotent.
- Keep the actual Android lock mechanism capability-aware and never promise remote removal of Android's native secure lock screen.

### P1-C — Verification
- Compile with the repository's configured JDK/Android Gradle Plugin.
- Test permission status and navigation across API 24, 29, 30, 31, 33, 34+.
- Test one Xiaomi/Redmi path separately; report unsupported OEM settings honestly.
- Test recovery success, wrong code, rate limiting, revoked member, expired request, duplicate approval, replayed command, offline device and process restart.

## Explicit non-goals / safety boundaries

- No silent permission grants or accessibility-driven clicking of system dialogs.
- No hidden/stealth camera, microphone, or location collection.
- A remote lock event does not implicitly authorize sensor capture.
- No claim that Device Admin prevents uninstall or that an ordinary app can remotely unlock Android's native secure keyguard.
- No universal promise that OEM autostart/background-pop-up controls can be opened or changed through public Android APIs.
