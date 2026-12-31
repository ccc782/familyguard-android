package com.neubofy.veto.family.a11y

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.neubofy.veto.family.core.EvidenceHub
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.lock.LockController
import com.neubofy.veto.family.permissions.PermissionCatalog
import com.neubofy.veto.family.permissions.PermissionCenterActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 无障碍防盗辅助层（GPL-3.0）：
 * - 保留防盗功能：锁机态拦截设置页/关机弹窗/下拉栏、音量与最近任务键过滤、锁屏人脸失败文案无声取证。
 * - 安全红线：严禁使用无障碍自动点击系统授权按钮，严禁自动代开无障碍开关；权限授权全部走系统页面由用户手动完成。
 */
class FamilyA11yService : AccessibilityService() {

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastRootReadMs = 0L
    @Volatile private var cachedTexts: List<String> = emptyList()

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        isConnected = true
        try {
            val store = FamilyStore.get(applicationContext)
            store.putSetting("a11y_last_connected_ms", System.currentTimeMillis().toString())
            store.audit("a11y_connected", "无障碍辅助引擎已连接（防盗监听模式）", store.myMemberId(), store.deviceName())
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isConnected = false
        if (activeInstance === this) activeInstance = null
        try { scope.cancel() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onInterrupt() {}

    /** 硬件按键过滤仅在挂失锁机态生效，日常绝不吞按键。 */
    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        try {
            if (event != null && FamilyStore.get(applicationContext).isLocked) {
                when (event.keyCode) {
                    android.view.KeyEvent.KEYCODE_VOLUME_UP,
                    android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
                    android.view.KeyEvent.KEYCODE_VOLUME_MUTE,
                    android.view.KeyEvent.KEYCODE_APP_SWITCH -> return true
                }
            }
        } catch (_: Exception) {}
        return super.onKeyEvent(event)
    }

    private fun collectTexts(root: AccessibilityNodeInfo?, event: AccessibilityEvent): List<String> {
        val out = ArrayList<String>()
        for (c in event.text) if (c != null) out.add(c.toString())
        val now = System.currentTimeMillis()
        if (now - lastRootReadMs < 300L && cachedTexts.isNotEmpty()) {
            out.addAll(cachedTexts)
            return out
        }
        if (root != null) {
            val visited = IntArray(1) { 0 }
            val stack = ArrayList<AccessibilityNodeInfo>()
            stack.add(root)
            while (stack.isNotEmpty() && visited[0] < 100 && out.size < 80) {
                val n = stack.removeAt(stack.size - 1)
                visited[0]++
                try {
                    val t = n.text ?: n.contentDescription
                    if (!t.isNullOrBlank()) out.add(t.toString())
                    for (i in 0 until n.childCount) {
                        val ch = n.getChild(i)
                        if (ch != null) stack.add(ch)
                    }
                } catch (_: Exception) {}
            }
        }
        lastRootReadMs = now
        cachedTexts = ArrayList(out)
        return out
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        try {
            val appCtx = applicationContext
            val store = FamilyStore.get(appCtx)
            val pkg = event.packageName?.toString() ?: return
            if (pkg == appCtx.packageName) return

            // 只处理锁机防盗拦截与锁屏人脸失败检测；不再处理任何权限弹窗自动允许
            val activeVigilance = store.isLocked || store.guardActive
            val needFullText = activeVigilance || (pkg == "com.android.systemui")
            if (!needFullText) return

            val texts = collectTexts(rootInActiveWindow, event)
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val action = A11yRules.decide(
                A11yRules.Input(
                    eventType = event.eventType,
                    pkg = pkg,
                    className = event.className?.toString(),
                    texts = texts,
                    isLocked = store.isLocked,
                    guardActive = store.guardActive,
                    keyguardLocked = km.isKeyguardLocked,
                    myPackage = appCtx.packageName
                ),
                autoGrantArmedUntilMs = 0L, // 永不开自动授权窗口
                powerGuardAlwaysOn = false
            )

            when (action) {
                A11yRules.Action.NONE -> {}
                A11yRules.Action.DISMISS_POWER_DIALOG -> {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    if (store.isLocked) {
                        mainHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 120L)
                        bringLockFront()
                    }
                }
                A11yRules.Action.COLLAPSE_SHADE -> performGlobalAction(GLOBAL_ACTION_BACK)
                A11yRules.Action.BOUNCE_SETTINGS_TO_LOCK,
                A11yRules.Action.BOUNCE_DANGEROUS_SETTINGS -> {
                    // 防盗保护：仅在挂失锁机态按规则拦截偷进设置（日常非锁机 A11yRules 已保证 NONE）
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    mainHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 100L)
                    if (store.isLocked) bringLockFront()
                    scope.launch {
                        try {
                            EvidenceHub.get(appCtx).triggerPipeline(
                                appCtx,
                                reason = "锁机状态非法进入系统设置(防盗辅助拦截)",
                                category = "a11y_settings_tamper",
                                cooldownSec = 120L,
                                includeAudioSnippet = false
                            )
                            store.audit("a11y_block_settings", "防盗辅助拦截设置页: $pkg", store.myMemberId(), store.deviceName())
                        } catch (_: Exception) {}
                    }
                }
                A11yRules.Action.FACE_FAIL_FORENSICS -> {
                    scope.launch {
                        try {
                            EvidenceHub.get(appCtx).triggerPipeline(
                                appCtx,
                                reason = "检测到锁屏人脸解锁失败提示：$pkg",
                                category = "a11y_face_fail",
                                cooldownSec = 20L,
                                force = false,
                                includeAudioSnippet = true,
                                audioSecs = 12L
                            )
                        } catch (_: Exception) {}
                    }
                }
                A11yRules.Action.CLICK_ALLOW -> {
                    // 安全红线：即使规则层产出 CLICK_ALLOW 也绝不执行自动点击系统授权按钮
                }
            }
        } catch (_: Exception) {
            // 无障碍异常不得导致服务崩溃
        }
    }

    private fun bringLockFront() {
        try {
            val i = Intent(this, Class.forName("com.neubofy.veto.family.ui.LockMachineActivity")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            startActivity(i)
        } catch (_: Exception) {
            try { performGlobalAction(GLOBAL_ACTION_HOME) } catch (_: Exception) {}
        }
    }

    companion object {
        @Volatile var isConnected: Boolean = false
            private set
        /** 权限自动代点模式已按安全红线停用，固定为 false 兼容旧引用 */
        const val permissionWizardRunning: Boolean = false
        @Volatile private var activeInstance: FamilyA11yService? = null

        fun componentFlat(ctx: Context): String =
            ComponentName(ctx.packageName, FamilyA11yService::class.java.name).flattenToString()

        fun isEnabledInSettings(ctx: Context): Boolean {
            val s = try { Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) } catch (_: Exception) { null } ?: return false
            val ours = componentFlat(ctx)
            return s.split(':').any { it.equals(ours, ignoreCase = true) }
        }

        fun openA11ySettings(ctx: Context) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
        }

        /** 历史签名兼容：不再自动点允许，仅做无害空实现；手动授权请使用权限中心 */
        @Deprecated("禁止自动点击系统授权按钮")
        fun armAutoGrantWindow(ctx: Context, seconds: Long = 90L) {
            // 空实现：不做任何自动授权设置
        }

        /** 只读查询无障碍是否已开启，绝不写入 Settings.Secure 代开 */
        fun trySelfEnableViaSecureSettings(ctx: Context): Boolean = isEnabledInSettings(ctx)

        /** 检测报告统一走九大类权限模型（实时系统 API 检测） */
        @JvmStatic
        fun buildPermissionReport(ctx: Context): String = PermissionCatalog.buildSummaryText(ctx)

        /** 兼容入口：改为打开九大类权限管理页，由用户手动在系统页授权 */
        @JvmStatic
        fun startOneClickPermissions(ctx: Context): String {
            PermissionCenterActivity.start(ctx)
            return "已打开九大类权限管理页（请手动在系统弹窗/设置页授权，软件不做自动点击）"
        }

        fun needsRestrictedSettingsHint(ctx: Context): Boolean =
            android.os.Build.VERSION.SDK_INT >= 33 && !LockController.writeSecureSettingsGranted(ctx)
    }
}
