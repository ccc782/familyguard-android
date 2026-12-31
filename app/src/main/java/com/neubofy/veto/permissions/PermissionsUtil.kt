package com.neubofy.veto.permissions

import android.content.Context

fun globalAppPermissions() = listOf(
    BatteryOptimizationsPermission(),
    UnusedAppRestrictionsPermission(),
    CameraPermission(),
    DeviceAdminPermission(),
    DoNotDisturbAccessPermission(),
    LocationPermission(),
    OverlayPermission(),
    RecordAudioPermission(),
    PhoneStatePermission(),
    WriteSecureSettingsPermission()
)

fun isMissingGlobalAppPermission(context: Context): Boolean {
    return globalAppPermissions().any { perm -> !perm.isGranted(context) }
}
