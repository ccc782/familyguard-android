package com.neubofy.veto.family.lock

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.core.LockPolicyRules
import com.neubofy.veto.family.core.LockTaskPolicy
import com.neubofy.veto.family.recovery.RecoveryManager
import com.neubofy.veto.family.ui.LockMachineActivity
import com.neubofy.veto.receiver.DeviceAdminReceiver
import kotlinx.coroutines.launch

object LockController {
    private const val LOCK_FSI_NOTIFICATION_ID = 0xF10C
    private const val LOCK_FSI_CHANNEL = "lock_screen_alert"
    private val lockNowHandler = Handler(Looper.getMainLooper())
    @Volatile private var pendingLockNowRunnable: Runnable? = null

    private fun cancelPendingLockNow() {
        pendingLockNowRunnable?.let { lockNowHandler.removeCallbacks(it) }
        pendingLockNowRunnable = null
    }

    @Volatile var onLockEngagedCallback: (() -> Unit)? = null

    /** DO（Lock Task 防退出）/ DA_ONLY（仅 DA lockNow 系统锁屏兜底）/ NONE（无设备管理锁机能力）。 */
    fun lockCapabilityLevel(ctx: Context): String = LockPolicyRules.level(isDeviceOwner(ctx), isAdminActive(ctx))

    private fun admin(ctx: Context): ComponentName =
        ComponentName(ctx.applicationContext, DeviceAdminReceiver::class.java)

    fun dpm(ctx: Context): DevicePolicyManager =
        ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    fun isDeviceOwner(ctx: Context): Boolean = try {
        dpm(ctx).isDeviceOwnerApp(ctx.packageName)
    } catch (_: Exception) { false }

    fun isAdminActive(ctx: Context): Boolean = try {
        dpm(ctx).isAdminActive(admin(ctx))
    } catch (_: Exception) { false }

    /**
     * 已安装的紧急拨号器包名。
     * Lock Task 下只有白名单包能启动，不把这些包加入白名单等于变相关闭紧急呼叫，
     * 因此锁机必须保留救援入口（FreeKiosk MIT 实现同款策略）。
     */
    private fun emergencyDialerPackages(ctx: Context): List<String> =
        LockTaskPolicy.EMERGENCY_DIALER_CANDIDATES.filter { pkg ->
            runCatching { ctx.packageManager.getPackageInfo(pkg, 0) }.isSuccess
        }

    /** Lock Task 白名单：本包在前，其后是真实存在的紧急拨号器。 */
    private fun lockTaskWhitelist(ctx: Context): Array<String> =
        LockTaskPolicy.whitelist(ctx.packageName, emergencyDialerPackages(ctx)).toTypedArray()

    /** Lock Task 特性位：屏蔽电源菜单/HOME/通知/系统信息；API 28 以下返回 0 表示不调用该 API。 */
    private fun lockTaskFeatures(ctx: Context): Int = LockTaskPolicy.featureFlags(
        sdk = Build.VERSION.SDK_INT,
        blockPowerMenu = true,
        allowKeyguard = false,
        allowNotifications = false,
        allowSystemInfo = false
    )

    /**
     * Ensure master location switch is ON. Uses DO setLocationEnabled when DO; otherwise uses WRITE_SECURE_SETTINGS
     * (granted via ADB or install -g) to raise location_mode when it is OFF. Never turns location OFF.
     */
    fun ensureLocationSwitchOn(ctx: Context): Boolean {
        val app = ctx.applicationContext
        if (isDeviceOwner(app)) {
            runCatching { dpm(app).setLocationEnabled(admin(app), true) }
        }
        try {
            if (Settings.Secure.getInt(app.contentResolver, "location_mode", 0) != 0) return true
            if (app.getString(com.neubofy.veto.R.string.app_name).isBlank()) return false
            val ok = Settings.Secure.putInt(app.contentResolver, "location_mode", 3)
            val now = Settings.Secure.getInt(app.contentResolver, "location_mode", 0)
            android.util.Log.i("LocationSwitch", "ensureLocationSwitchOn via WRITE_SECURE_SETTINGS ok=$ok now=$now")
            return now != 0
        } catch (e: Exception) {
            android.util.Log.w("LocationSwitch", "location_mode write failed: ${e.message}")
            return false
        }
    }

    /** Base anti-tamper that stays on in normal daily life (does NOT restrict owner's network/Wi-Fi). */
    fun applyBaseAntiTamper(ctx: Context) {
        if (!isDeviceOwner(ctx)) return
        val d = dpm(ctx); val a = admin(ctx)
        runCatching { d.setUninstallBlocked(a, ctx.packageName, true) }
        runCatching { d.addUserRestriction(a, UserManager.DISALLOW_FACTORY_RESET) }
        runCatching { d.addUserRestriction(a, UserManager.DISALLOW_SAFE_BOOT) }
        // 安全红线：不在自动流程中调用 setPermissionGrantState 静默授予运行时权限，权限一律用户手动授权
    }

    /**
     * Cross-brand (Xiaomi/OPPO/vivo/Huawei/Samsung) zero-dialog permission grant using Device Owner.
     * Scoped ONLY to our own package and permissions declared in our manifest — never touches other apps.
     */
    @Deprecated("Phase 1 安全要求：禁止静默获取权限，保留签名兼容但不自动调用")
    fun grantRuntimePermissionsViaDo(ctx: Context) {
        if (!isDeviceOwner(ctx)) return
        val d = dpm(ctx); val a = admin(ctx)
        val perms = arrayOf(
            android.Manifest.permission.CAMERA,
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_COARSE_LOCATION,
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            android.Manifest.permission.READ_PHONE_STATE,
            android.Manifest.permission.READ_PHONE_NUMBERS,
            android.Manifest.permission.CALL_PHONE,
            android.Manifest.permission.POST_NOTIFICATIONS,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.ACTIVITY_RECOGNITION
        )
        for (p in perms) {
            runCatching {
                d.setPermissionGrantState(a, ctx.packageName, p, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
            }
        }
    }

    fun releaseBaseAntiTamper(ctx: Context) {
        if (!isDeviceOwner(ctx)) return
        val d = dpm(ctx); val a = admin(ctx)
        runCatching { d.setUninstallBlocked(a, ctx.packageName, false) }
        runCatching { d.clearUserRestriction(a, UserManager.DISALLOW_FACTORY_RESET) }
        runCatching { d.clearUserRestriction(a, UserManager.DISALLOW_SAFE_BOOT) }
    }

    fun applyLockdownRestrictions(ctx: Context, active: Boolean) {
        val d = dpm(ctx); val a = admin(ctx)
        if (!isDeviceOwner(ctx)) return
        if (active) {
            val restrictions = listOf(
                UserManager.DISALLOW_AIRPLANE_MODE,
                UserManager.DISALLOW_CHANGE_WIFI_STATE,
                UserManager.DISALLOW_CONFIG_LOCATION,
                UserManager.DISALLOW_MICROPHONE_TOGGLE,
                UserManager.DISALLOW_CAMERA_TOGGLE,
                UserManager.DISALLOW_USER_SWITCH,
                UserManager.DISALLOW_ADD_USER
            )
            restrictions.forEach { r -> runCatching { d.addUserRestriction(a, r) } }
            runCatching { d.setKeyguardDisabledFeatures(a, DevicePolicyManager.KEYGUARD_DISABLE_BIOMETRICS) }
            runCatching { d.setLocationEnabled(a, true) }
            runCatching { d.setStatusBarDisabled(a, true) }
            runCatching {
                val wm = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
                if (!wm.isWifiEnabled) wm.setWifiEnabled(true)
            }
        } else {
            val restrictions = listOf(
                UserManager.DISALLOW_AIRPLANE_MODE,
                UserManager.DISALLOW_CHANGE_WIFI_STATE,
                UserManager.DISALLOW_CONFIG_LOCATION,
                UserManager.DISALLOW_MICROPHONE_TOGGLE,
                UserManager.DISALLOW_CAMERA_TOGGLE,
                UserManager.DISALLOW_USER_SWITCH,
                UserManager.DISALLOW_ADD_USER
            )
            restrictions.forEach { r -> runCatching { d.clearUserRestriction(a, r) } }
            runCatching { d.setKeyguardDisabledFeatures(a, 0) }
            runCatching { d.setStatusBarDisabled(a, false) }
        }
    }

    fun engageLock(ctx: Context, silentTrack: Boolean = true) {
        val app = ctx.applicationContext
        val store = FamilyStore.get(app)
        store.isLocked = true
        store.guardActive = true
        applyBaseAntiTamper(app)
        if (isDeviceOwner(app)) {
            val d = dpm(app); val a = admin(app)
            // Remember current keyguard-disabled state so unlock restores it
            if (store.isUserUnlockedNow()) {
                try { store.mirrorLockSettingsToDp() } catch (_: Exception) {}
            }
            // No CE-dependent writes before this point; keyguard/lockTask/home/DP policies below all run pre-unlock.
            runCatching { d.setKeyguardDisabled(a, true) }
            val homeIntentFilter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            val lockHome = ComponentName(app, LockMachineActivity::class.java) // alias name set below
            val aliasCn = ComponentName(app.packageName, app.packageName + ".family.ui.LockHomeAlias")
            runCatching { app.packageManager.setComponentEnabledSetting(aliasCn, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, android.content.pm.PackageManager.DONT_KILL_APP) }
            runCatching { d.setLockTaskPackages(a, lockTaskWhitelist(app)) }
            // setLockTaskFeatures 自 API 28 起才有，低版本调用会 NoSuchMethodError（FreeKiosk 已踩坑）
            if (Build.VERSION.SDK_INT >= LockTaskPolicy.MIN_SDK_LOCK_TASK_FEATURES) {
                runCatching { d.setLockTaskFeatures(a, lockTaskFeatures(app)) }
            }
            runCatching { d.addPersistentPreferredActivity(a, homeIntentFilter, aliasCn) }
        }
        applyLockdownRestrictions(app, true)
        applyLostPhoneIsolation(app, true)
        launchLockScreen(app)
        if (!isDeviceOwner(app) && isAdminActive(app)) {
            // 普通 DA 无法禁止 HOME/最近任务，依靠系统 Keyguard 底层 PIN 兜底；
            // 先 launchLockScreen 再延迟 lockNow，使 showWhenLocked 锁机页覆盖在系统锁屏上层（ROM 时序未经全部真机验证）
            cancelPendingLockNow()
            val r = Runnable {
                if (FamilyStore.get(app).isLocked) runCatching { dpm(app).lockNow() }
            }
            pendingLockNowRunnable = r
            lockNowHandler.postDelayed(r, 600L)
        }
        runCatching { RecoveryManager.get(app).onLockEngaged() }
        runCatching { onLockEngagedCallback?.invoke() }
        // Asynchronously push an immediate location/photo snapshot 1.5s after lock engagement without blocking caller.
        try {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                kotlinx.coroutines.delay(1500L)
                try {
                    com.neubofy.veto.family.core.EvidenceHub.get(app).triggerPipeline(
                        app, "lock_engage_fast", category = "lock_engage_fast",
                        cooldownSec = 45L, includeAudioSnippet = false
                    )
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    /**
     * Full isolation ONLY during lost-phone lock (isLocked): prevents the holder from connecting a PC
     * via ADB to bypass DO, and prevents installing apps. Removed automatically on family unlock.
     * Guard mode alone intentionally does NOT enable this so owners never lose ADB by accident.
     */
    fun applyLostPhoneIsolation(ctx: Context, locked: Boolean) {
        if (!isDeviceOwner(ctx)) return
        val d = dpm(ctx); val a = admin(ctx)
        val iso = listOf(
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_INSTALL_APPS
        )
        if (locked) {
            iso.forEach { r -> runCatching { d.addUserRestriction(a, r) } }
            runCatching { d.setMaximumTimeToLock(a, 15_000L) }
        } else {
            iso.forEach { r -> runCatching { d.clearUserRestriction(a, r) } }
            // 解锁必须恢复系统自动锁屏超时限制（0 = 不限制，恢复用户自己设置的超时值）
            runCatching { d.setMaximumTimeToLock(a, 0L) }
        }
    }

    fun unlock(ctx: Context, byLocal: Boolean = false): Boolean {
        val app = ctx.applicationContext
        cancelPendingLockNow()
        val store = FamilyStore.get(app)
        store.isLocked = false
        store.guardActive = false
        SirenService.stop(app)
        applyLostPhoneIsolation(app, false)
        if (isDeviceOwner(app)) {
            val d = dpm(app); val a = admin(app)
            runCatching { d.clearPackagePersistentPreferredActivities(a, app.packageName) }
            runCatching {
                val aliasCn = ComponentName(app.packageName, app.packageName + ".family.ui.LockHomeAlias")
                app.packageManager.setComponentEnabledSetting(aliasCn, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, android.content.pm.PackageManager.DONT_KILL_APP)
            }
            runCatching { d.setLockTaskPackages(a, arrayOf()) }
            runCatching { d.setKeyguardDisabled(a, false) }
            runCatching { d.setStatusBarDisabled(a, false) }
        }
        runCatching {
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(LOCK_FSI_NOTIFICATION_ID)
        }
        applyLockdownRestrictions(app, false)
        store.putSetting("prev_keyguard_disabled", "")
        sendStopLockTaskBroadcast(app)
        LockMachineActivity.finishIfRunning()
        try { if (store.isUserUnlockedNow()) store.audit("unlock", if (byLocal) "本机输入家庭口令解锁" else "家庭成员远程解锁", store.myMemberId(), store.deviceName()) } catch (_: Exception) {}
        return true
    }

    fun setSiren(ctx: Context, on: Boolean) {
        val store = FamilyStore.get(ctx)
        store.isSirenOn = on
        if (on) SirenService.start(ctx) else SirenService.stop(ctx)
    }

    fun enforceLockPolicies(ctx: Context) {
        val app = ctx.applicationContext
        val store = FamilyStore.get(app)
        if (!store.isLocked) return
        applyBaseAntiTamper(app)
        applyLockdownRestrictions(app, true)
        applyLostPhoneIsolation(app, true)
        if (isDeviceOwner(app)) {
            val d = dpm(app); val a = admin(app)
            runCatching { d.setKeyguardDisabled(a, true) }
            runCatching {
                if (!d.isLockTaskPermitted(app.packageName)) {
                    d.setLockTaskPackages(a, lockTaskWhitelist(app))
                }
                if (Build.VERSION.SDK_INT >= LockTaskPolicy.MIN_SDK_LOCK_TASK_FEATURES) {
                    d.setLockTaskFeatures(a, lockTaskFeatures(app))
                }
                d.setStatusBarDisabled(a, true)
            }
            runCatching {
                if (androidx.core.app.ActivityCompat.checkSelfPermission(app, android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) Unit
                else d.setLocationEnabled(a, true)
            }
            runCatching {
                val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
                if (!wm.isWifiEnabled) wm.setWifiEnabled(true)
            }
        }
        if (!LockMachineActivity.isVisible) launchLockScreen(app)
    }

    private fun sendStopLockTaskBroadcast(ctx: Context) {
        ctx.sendBroadcast(Intent(LockMachineActivity.ACTION_RELEASE_LOCK).setPackage(ctx.packageName))
    }

    fun launchLockScreen(ctx: Context) {
        val app = ctx.applicationContext
        try {
            val intent = Intent(app, LockMachineActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            app.startActivity(intent)
        } catch (e: Exception) {
            android.util.Log.w("LockController", "launchLockScreen failed: ${e.message}")
        }
        postLockFullScreenIntent(app)
    }

    /** 非 DO 无 Lock Task 防退出，用高优先级全屏通知兜底拉起锁机页；用户撤销通知/FSI 权限时静默降级不崩溃。 */
    private fun postLockFullScreenIntent(ctx: Context) {
        runCatching {
            val app = ctx.applicationContext
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(LOCK_FSI_CHANNEL, "锁机防退出提醒", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val pi = PendingIntent.getActivity(
                app, LOCK_FSI_NOTIFICATION_ID,
                Intent(app, LockMachineActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(app, LOCK_FSI_CHANNEL)
                .setSmallIcon(com.neubofy.veto.R.drawable.ic_notifications)
                .setContentTitle("设备处于挂失锁定状态")
                .setContentText("点按返回锁机保护页")
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setAutoCancel(false)
                .build()
            nm.notify(LOCK_FSI_NOTIFICATION_ID, n)
        }
    }

    /** Optional DO config for pre-unlock owner info on standard system lock screen (only when not locked). */
    fun applyLockScreenOwnerInfo(ctx: Context) {
        val store = FamilyStore.get(ctx)
        if (store.isLocked || !isDeviceOwner(ctx)) return
        val phones = store.contactPhones()
        if (phones.isNotBlank()) {
            runCatching { dpm(ctx).setDeviceOwnerLockScreenInfo(admin(ctx), "家庭守护设备 · 紧急联系 $phones") }
        }
    }

    fun writeSecureSettingsGranted(ctx: Context): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
}
