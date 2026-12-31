package com.neubofy.veto.family.a11y

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.neubofy.veto.family.core.EvidenceHub
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.lock.LockController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Accessibility assist layer — complements Device Owner (does NOT replace it).
 * Runs silently; never posts notifications on the target phone.
 */
class FamilyA11yService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastRootReadMs = 0L
    @Volatile private var cachedTexts: List<String> = emptyList()
    @Volatile private var autoClicksDone = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        isConnected = true
        try {
            val store = FamilyStore.get(applicationContext)
            store.putSetting("a11y_last_connected_ms", System.currentTimeMillis().toString())
            store.audit("a11y_connected", "无障碍辅助引擎已连接", store.myMemberId(), store.deviceName())
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isConnected = false
        if (activeInstance === this) activeInstance = null
        permissionWizardRunning = false
        mainHandler.removeCallbacks(wizardTickRunnable)
        try { scope.cancel() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onInterrupt() {
        // System interrupt: nothing stateful to cancel here
    }

    /**
     * Filter hardware key events in full lock mode so volume sliders/popups never appear over the lock screen.
     * Honest boundary: KEYCODE_POWER long-press timing lives in PhoneWindowManager system policy before this filter,
     * so we do NOT claim key filtering alone blocks the power menu — window-based dismissal handles that part.
     */
    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        try {
            if (event != null) {
                val isLocked = FamilyStore.get(applicationContext).isLocked
                if (isLocked) {
                    when (event.keyCode) {
                        android.view.KeyEvent.KEYCODE_VOLUME_UP,
                        android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
                        android.view.KeyEvent.KEYCODE_VOLUME_MUTE,
                        android.view.KeyEvent.KEYCODE_APP_SWITCH -> return true
                    }
                }
            }
        } catch (_: Exception) {}
        return super.onKeyEvent(event)
    }

    private fun collectTexts(root: AccessibilityNodeInfo?, event: AccessibilityEvent): List<String> {
        val out = ArrayList<String>()
        for (c in event.text) {
            if (c != null) out.add(c.toString())
        }
        val now = System.currentTimeMillis()
        // Avoid walking full accessibility tree on every 80ms content-changed event; cache 300ms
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
        if (permissionWizardRunning) {
            try {
                val nowMs = System.currentTimeMillis()
                if (nowMs - wizardLastEventMs >= 600L) {
                    wizardLastEventMs = nowMs
                    lastWizardClassName = event.className?.toString()
                    lastWizardPkg = event.packageName?.toString()
                    synchronized(wizardHandleLock) {
                        handleWizardWindow(rootInActiveWindow, lastWizardClassName, lastWizardPkg)
                    }
                }
            } catch (_: Exception) {}
            // While wizard is active it owns screen navigation; keep original A11yRules logic intact below for normal runs.
            return
        }
        try {
            val appCtx = applicationContext
            val store = FamilyStore.get(appCtx)
            val pkg = event.packageName?.toString() ?: return
            if (pkg == appCtx.packageName) return

            // Fast exit in pure normal daily state: only need texts if face detection or armed window
            val now = System.currentTimeMillis()
            val armedUntil = store.getSetting("a11y_auto_grant_until", "0").toLongOrNull() ?: 0L
            val powerDaily = store.getSetting("a11y_power_guard_daily", "0") == "1"
            val activeVigilance = store.isLocked || store.guardActive

            val needFullText = activeVigilance || powerDaily || now < armedUntil ||
                (pkg == "com.android.systemui")
            if (!needFullText) return

            val texts = collectTexts(rootInActiveWindow, event)
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val keyguardLocked = km.isKeyguardLocked

            val action = A11yRules.decide(
                A11yRules.Input(
                    eventType = event.eventType,
                    pkg = pkg,
                    className = event.className?.toString(),
                    texts = texts,
                    isLocked = store.isLocked,
                    guardActive = store.guardActive,
                    keyguardLocked = keyguardLocked,
                    myPackage = appCtx.packageName,
                    nowMs = now
                ),
                autoGrantArmedUntilMs = armedUntil,
                powerGuardAlwaysOn = powerDaily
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
                A11yRules.Action.COLLAPSE_SHADE -> {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                A11yRules.Action.BOUNCE_SETTINGS_TO_LOCK,
                A11yRules.Action.BOUNCE_DANGEROUS_SETTINGS -> {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    mainHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 100L)
                    if (store.isLocked) bringLockFront()
                    scope.launch {
                        try {
                            EvidenceHub.get(appCtx).triggerPipeline(
                                appCtx,
                                reason = if (action == A11yRules.Action.BOUNCE_SETTINGS_TO_LOCK) "锁机状态非法进入系统设置(无障碍拦截)" else "防盗状态尝试进入敏感设置页(无障碍拦截)",
                                category = "a11y_settings_tamper",
                                cooldownSec = 120L,
                                includeAudioSnippet = false
                            )
                            store.audit("a11y_block_settings", "无障碍拦截设置页操作: $pkg", store.myMemberId(), store.deviceName())
                        } catch (_: Exception) {}
                    }
                }
                A11yRules.Action.FACE_FAIL_FORENSICS -> {
                    // Pure silent evidence: no notification on target phone, broadcast evidence to all family phones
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
                    // 90s 授权辅助窗口只允许点击明确属于「家庭守护」的权限弹窗，绝不替别的 App 点允许
                    val mentionsUs = texts.any { it.contains("家庭守护") || it.contains("Veto") }
                    if (autoClicksDone < 8 && now < armedUntil && mentionsUs) {
                        if (clickAllowButton()) {
                            autoClicksDone++
                            if (autoClicksDone >= 6) {
                                store.putSetting("a11y_auto_grant_until", "0")
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Never let accessibility exceptions crash service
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

    private fun clickAllowButton(): Boolean {
        val root = rootInActiveWindow ?: return false
        val labels = listOf("始终允许", "仅在使用中允许", "使用应用时允许", "允许", "开启", "确定", "启用", "Allow", "Always allow", "While using the app")
        for (label in labels) {
            val nodes = root.findAccessibilityNodeInfosByText(label) ?: continue
            for (n in nodes) {
                val t = (n.text ?: n.contentDescription)?.toString()?.trim() ?: ""
                if (t.equals(label, ignoreCase = true) || t.lowercase() in listOf("允许", "始终允许", "仅在使用中允许", "使用应用时允许")) {
                    var cur: AccessibilityNodeInfo? = n
                    for (depth in 0..3) {
                        if (cur != null && cur.isClickable) {
                            return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        }
                        cur = cur?.parent
                    }
                }
            }
        }
        return false
    }

    private data class WizardStep(
        val type: String,
        val intents: List<Intent>,
        val timeoutMs: Long = 7000L,
        val label: String = ""
    )

    @Volatile private var lastWizardClassName: String? = null
    @Volatile private var lastWizardPkg: String? = null
    @Volatile private var lastWizardPollMs: Long = 0L
    @Volatile private var wizardAdvancing: Boolean = false

    private val wizardTickRunnable = object : Runnable {
        override fun run() {
            if (!permissionWizardRunning) return
            try { tickWizard() } catch (_: Exception) {}
            if (permissionWizardRunning) {
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

    private fun tickWizard() {
        if (wizardAdvancing) return
        val step: WizardStep? = synchronized(wizardStateLock) { wizardSteps.getOrNull(wizardIndex) }
        if (step == null) { finishWizard(); return }
        // 系统 API 判完成：该项权限已开启 -> 内部打钩落盘并立即进入下一项（已开项秒跳过）
        if (isStepGrantedNow(step.type)) {
            markStepDone(step.type, step.label)
            advanceWizardAfterDelay()
            return
        }
        wizardProgressText = "正在开启第 ${wizardIndex + 1}/${wizardSteps.size} 项：${step.label}（已完成 ${wizardDoneSnapshot().size} 项）"
        val now = System.currentTimeMillis()
        if (now - lastWizardPollMs >= 1000L) {
            lastWizardPollMs = now
            synchronized(wizardHandleLock) {
                try { handleWizardWindow(rootInActiveWindow, lastWizardClassName, lastWizardPkg) } catch (_: Exception) {}
            }
        }
        val elapsed = now - wizardStepStartMs
        val sinceProg = now - wizardLastProgressMs
        if (PermissionWizardRules.shouldAdvanceStep(elapsed, sinceProg, step!!.timeoutMs, 3000L)) {
            // 超时最后一刻再查一次是否已开成：没开成才记为跳过项
            if (!isStepGrantedNow(step.type)) {
                synchronized(wizardStateLock) { wizardSkippedIds.add(step.type) }
            } else {
                markStepDone(step.type, step.label)
            }
            // 只在系统设置/授权页按返回，绝不在未知窗口乱按返回键
            if (PermissionWizardRules.shouldHandleWindow(lastWizardPkg.orEmpty(), true, applicationContext.packageName) || lastWizardPkg.orEmpty().endsWith("packageinstaller")) {
                try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) {}
            }
            advanceWizardAfterDelay()
        }
    }

    private fun wizardDoneSnapshot(): Set<String> = synchronized(wizardStateLock) { HashSet(wizardDoneIds) }

    private fun markStepDone(type: String, label: String) {
        synchronized(wizardStateLock) {
            wizardDoneIds.add(type)
        }
        try {
            val store = FamilyStore.get(applicationContext)
            store.putSetting("perm_wizard_done_ids", wizardDoneSnapshot().joinToString(","))
        } catch (_: Exception) {}
        wizardProgressText = "已打勾：$label（累计 ${wizardDoneSnapshot().size} 项）"
    }

    private fun isStepGrantedNow(type: String): Boolean {
        val ctx = applicationContext
        return try {
            when (type) {
                PermissionWizardRules.STEP_APP_PERMISSIONS ->
                    ctx.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                        ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                        ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
                PermissionWizardRules.STEP_BATTERY ->
                    (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
                PermissionWizardRules.STEP_DEVICE_ADMIN -> LockController.isAdminActive(ctx)
                PermissionWizardRules.STEP_DND ->
                    (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).isNotificationPolicyAccessGranted
                PermissionWizardRules.STEP_OVERLAY -> Settings.canDrawOverlays(ctx)
                PermissionWizardRules.STEP_EXACT_ALARM ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                        (ctx.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).canScheduleExactAlarms()
                    else true
                PermissionWizardRules.STEP_AUTOSTART, PermissionWizardRules.STEP_BG_POPUP ->
                    ("step_done_flag:" + type) in wizardClickedSnapshot()
                else -> false
            }
        } catch (_: Exception) { false }
    }

    private fun markWizardProgress() {
        wizardLastProgressMs = System.currentTimeMillis()
    }

    private fun advanceWizardAfterDelay() {
        if (wizardAdvancing) return
        wizardAdvancing = true
        mainHandler.postDelayed({
            try { advanceWizardStep() } catch (_: Exception) { wizardAdvancing = false }
        }, 500L)
    }

    private fun advanceWizardStep() {
        wizardAdvancing = false
        if (!permissionWizardRunning) return
        val size: Int
        val nextIdx: Int
        synchronized(wizardStateLock) {
            nextIdx = wizardIndex + 1
            size = wizardSteps.size
            if (nextIdx < size) {
                prepareWizardStepLocked(nextIdx)
            }
        }
        if (nextIdx >= size) {
            finishWizard()
        } else {
            mainHandler.post {
                if (permissionWizardRunning) {
                    try { launchCurrentWizardStep() } catch (_: Exception) {}
                }
            }
        }
    }

    private fun launchCurrentWizardStep() {
        val step: WizardStep? = synchronized(wizardStateLock) { wizardSteps.getOrNull(wizardIndex) }
        if (step == null) { finishWizard(); return }
        while (wizardIntentIdx < step.intents.size) {
            val intent = step.intents[wizardIntentIdx].addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            wizardIntentIdx++
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // Try fallback intent for this step (e.g. another OEM autostart component)
            }
        }
        // No intent could be launched on this device; skip quickly without crashing
        mainHandler.postDelayed({ advanceWizardStep() }, 600L)
    }

    private fun finishWizard() {
        val alreadyDone: Boolean
        synchronized(wizardStateLock) {
            alreadyDone = !permissionWizardRunning
            permissionWizardRunning = false
        }
        if (alreadyDone) return
        mainHandler.removeCallbacks(wizardTickRunnable)
        val appCtx = applicationContext
        // 退出前最后补查一次当前剩余项是否已实际开启
        try {
            val cur = synchronized(wizardStateLock) { wizardSteps.getOrNull(wizardIndex) }
            if (cur != null && isStepGrantedNow(cur.type)) markStepDone(cur.type, cur.label)
        } catch (_: Exception) {}
        val doneCnt = wizardDoneSnapshot().size
        val totalCnt = wizardSteps.size
        wizardProgressText = "权限开启流程结束：打勾完成 $doneCnt/$totalCnt 项"
        try {
            val doneSet = wizardDoneSnapshot()
            val lines = wizardSteps.mapIndexed { idx, st ->
                val mark = if (doneSet.contains(st.type)) "✅" else "⚠️"
                "${idx + 1}. $mark ${st.label}"
            }
            val summary = "本次权限队列执行结果（打勾 $doneCnt/$totalCnt 项）：\n" + lines.joinToString("\n") +
                "\n\n点「继续第2步」去建家庭/进家庭；对 ⚠️ 项可点「重试未完成权限」。"
            FamilyStore.get(appCtx).putSetting("perm_wizard_last_summary", summary)
        } catch (_: Exception) {}
        try {
            val store = FamilyStore.get(appCtx)
            store.audit("perm_wizard_done", "无障碍权限队列执行完成：打勾 $doneCnt/$totalCnt 项", store.myMemberId(), store.deviceName())
        } catch (_: Exception) {}
        mainHandler.postDelayed({
            try {
                val cls = Class.forName("com.neubofy.veto.family.ui.FamilyActivity")
                val i = Intent(appCtx, cls).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
                appCtx.startActivity(i)
            } catch (_: Exception) {}
            try {
                Toast.makeText(appCtx, "权限自动开启完成：打勾 $doneCnt/$totalCnt 项，可继续第 2 步建家庭/进家庭", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {}
        }, 300L)
    }

    private fun hasClickableParent(node: AccessibilityNodeInfo, maxUp: Int): Boolean {
        var cur = try { node.parent } catch (_: Exception) { null }
        var d = 0
        while (cur != null && d < maxUp) {
            try { if (cur.isClickable) return true } catch (_: Exception) { return false }
            cur = try { cur.parent } catch (_: Exception) { null }
            d++
        }
        return false
    }

    private fun handleWizardWindow(root: AccessibilityNodeInfo?, windowClassName: String?, eventPkg: String?) {
        if (root == null || !permissionWizardRunning) return
        val myPkg = applicationContext.packageName
        val rootPkg = try { root.packageName?.toString() } catch (_: Exception) { null }
        val winPkg = rootPkg ?: eventPkg ?: ""
        if (winPkg == myPkg) return
        lastWizardPkg = winPkg
        // 精准安全阀：只有用户切到真正的第三方 App（非系统设置/权限组件）才取消向导；
        // 回到桌面或停留在本 App 自身界面只是不动作，绝不直接杀掉整个队列。
        if (winPkg != myPkg && PermissionWizardRules.isForeignAppWindowForWizard(winPkg, myPkg)) {
            try { FamilyStore.get(applicationContext).audit("perm_wizard_cancel", "用户切到第三方应用 $winPkg，权限向导停止", "", "") } catch (_: Exception) {}
            finishWizard()
            return
        }
        if (winPkg == myPkg || winPkg.isBlank()) return
        val isWizardWindow = PermissionWizardRules.shouldHandleWindow(winPkg, permissionWizardRunning, myPkg) ||
            PermissionWizardRules.isPermissionGrantWindow(winPkg, windowClassName)
        if (!isWizardWindow) return

        var inDialog = PermissionWizardRules.isDialogClassName(windowClassName) || PermissionWizardRules.isDialogClassName(root.className?.toString()) ||
            PermissionWizardRules.isPermissionGrantWindow(winPkg, windowClassName)
        val buttons = ArrayList<Pair<String, AccessibilityNodeInfo>>()
        val switches = ArrayList<Pair<String, AccessibilityNodeInfo>>()
        val textNodes = ArrayList<Pair<String, AccessibilityNodeInfo>>()

        val visited = IntArray(1) { 0 }
        val stack = ArrayList<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty() && visited[0] < 150) {
            val n = stack.removeAt(stack.size - 1)
            visited[0]++
            try {
                val cls = n.className?.toString() ?: ""
                if (PermissionWizardRules.isDialogClassName(cls)) inDialog = true
                val t = n.text?.toString()?.trim().orEmpty()
                val cd = n.contentDescription?.toString()?.trim().orEmpty()
                val label = if (t.isNotEmpty()) t else cd
                val isSwitch = cls.contains("Switch") || cls.contains("ToggleButton") ||
                    (n.isCheckable && !cls.contains("RadioButton"))
                if (isSwitch) {
                    switches.add(label to n)
                }
                if (label.isNotEmpty() && label.length <= 40) {
                    textNodes.add(label to n)
                    if (!isSwitch && label.length <= 20 && (n.isClickable || hasClickableParent(n, 3))) {
                        buttons.add(label to n)
                    }
                }
                for (i in 0 until n.childCount) {
                    val ch = n.getChild(i)
                    if (ch != null) stack.add(ch)
                }
            } catch (_: Exception) {}
        }

        val stepType: String? = synchronized(wizardStateLock) { wizardSteps.getOrNull(wizardIndex)?.type }
        if (stepType == null) return

        // 1) Dialogs and device-admin confirmation: click affirmative button ONLY (never touch switches in dialogs).
        val pageAllText = textNodes.joinToString(" ") { it.first }
        val pageHasOurName = pageAllText.contains("家庭守护") || pageAllText.contains("Veto")
        val isPermPkg = winPkg.contains("permissioncontroller") || winPkg.endsWith("packageinstaller") || winPkg.contains("permissionmanager")
        if (inDialog || stepType == PermissionWizardRules.STEP_DEVICE_ADMIN) {
            if (!pageHasOurName && stepType != PermissionWizardRules.STEP_DEVICE_ADMIN && !isPermPkg) return
            val labels = buttons.map { it.first }.filter { !PermissionWizardRules.isForbiddenLabel(it) }
            val chosen = PermissionWizardRules.chooseButtonToClick(labels)
                ?: labels.firstOrNull { PermissionWizardRules.isPositiveLabel(it) }
            if (chosen != null) {
                val target = buttons.firstOrNull { it.first == chosen }
                if (target != null && clickNodeOrParent(target.second, 3)) {
                    markWizardProgress()
                }
            }
            return
        }

        // 非弹窗设置页也可能内嵌「允许」确认按钮（如小米电池白名单 Activity 型确认页）：电池/闹钟步优先点精确「允许」按钮
        if (stepType == PermissionWizardRules.STEP_BATTERY || stepType == PermissionWizardRules.STEP_EXACT_ALARM) {
            val allowBtn = buttons.firstOrNull { (lbl, _) -> lbl.trim() in setOf("始终允许", "允许") }
            if (allowBtn != null && clickNodeOrParent(allowBtn.second, 3, true)) {
                markWizardProgress()
                return
            }
        }

        // 2) Overlay page: toggle unchecked switches matching our step rules ON.
        if (stepType == PermissionWizardRules.STEP_OVERLAY) {
            for ((label, sw) in switches) {
                if (sw.isChecked) continue
                val effLabel = if (label.isNotEmpty()) label else rowLabelFor(sw)
                if (!isSwitchForOurApp(label, effLabel, switches.size, pageHasOurName)) continue
                if (!PermissionWizardRules.shouldToggleSwitch(stepType, false, effLabel)) continue
                if (toggleSwitchOn(sw)) {
                    markWizardProgress()
                    return
                }
            }
            return
        }

        // 3) DND page: toggle switch on detail page if present; otherwise click our app row into detail page once.
        if (stepType == PermissionWizardRules.STEP_DND) {
            for ((label, sw) in switches) {
                if (sw.isChecked) continue
                val effLabel = if (label.isNotEmpty()) label else rowLabelFor(sw)
                if (!isSwitchForOurApp(label, effLabel, switches.size, pageHasOurName)) continue
                if (PermissionWizardRules.shouldToggleSwitch(stepType, false, effLabel)) {
                    if (toggleSwitchOn(sw)) { markWizardProgress(); return }
                }
            }
            if (clickAppRowOnce(textNodes)) return
            return
        }

        // 4) Battery optimization: dialog handled above; list page -> click our app row (opens 允许/拒绝 dialog).
        if (stepType == PermissionWizardRules.STEP_BATTERY) {
            for ((label, sw) in switches) {
                if (sw.isChecked) continue
                val effLabel = if (label.isNotEmpty()) label else rowLabelFor(sw)
                if (!isSwitchForOurApp(label, effLabel, switches.size, pageHasOurName)) continue
                if (PermissionWizardRules.shouldToggleSwitch(stepType, false, effLabel)) {
                    if (toggleSwitchOn(sw)) { markWizardProgress(); return }
                }
            }
            if (clickAppRowOnce(textNodes)) return
            return
        }

        // 5) App permissions: toggle permission switches on current page; on app detail root click "权限" row once.
        if (stepType == PermissionWizardRules.STEP_APP_PERMISSIONS) {
            var toggledAny = false
            for ((label, sw) in switches) {
                if (sw.isChecked) continue
                val effLabel = if (label.isNotEmpty()) label else rowLabelFor(switchNode = sw)
                if (!isSwitchForOurApp(label, effLabel, switches.size, pageHasOurName)) continue
                if (PermissionWizardRules.shouldToggleSwitch(stepType, false, effLabel) &&
                    !PermissionWizardRules.isForbiddenLabel(rowLabelFor(sw))
                ) {
                    if (toggleSwitchOn(sw)) toggledAny = true
                }
            }
            if (toggledAny) { markWizardProgress(); return }
            // MIUI PermissionsEditorActivity 权限行（右侧显示禁止/允许文字，点行进弹窗选择）逐项点入并自动选“允许”
            val permRowLabels = listOf("麦克风", "录音", "相机", "位置信息", "定位")
            for (pl in permRowLabels) {
                val key = "perm_row_clicked:" + pl
                if (key in wizardClickedSnapshot()) continue
                val rowNode = textNodes.firstOrNull { (lbl, _) -> lbl == pl || (lbl.startsWith(pl) && lbl.length <= pl.length + 4) }
                if (rowNode != null) {
                    if (clickNodeOrParent(rowNode.second, 3, true)) {
                        synchronized(wizardStateLock) { wizardClickedKeys.add(key) }
                        markWizardProgress()
                        return
                    }
                }
            }
            if (switches.isEmpty()) {
                val permEntry = textNodes.firstOrNull { (lbl, _) ->
                    val l = lbl.trim()
                    (l == "权限" || l == "应用权限" || l.equals("Permissions", ignoreCase = true)) && !PermissionWizardRules.isForbiddenLabel(l)
                }
                if (permEntry != null && "perm_entry_clicked" !in wizardClickedSnapshot()) {
                    if (clickNodeOrParent(permEntry.second, 4)) {
                        synchronized(wizardStateLock) { wizardClickedKeys.add("perm_entry_clicked") }
                        markWizardProgress()
                        return
                    }
                }
            }
            return
        }

        // 精确闹钟页：开启本应用闹钟权限开关
        if (stepType == PermissionWizardRules.STEP_EXACT_ALARM) {
            for ((label, sw) in switches) {
                if (sw.isChecked) continue
                val effLabel = if (label.isNotEmpty()) label else rowLabelFor(sw)
                if (!isSwitchForOurApp(label, effLabel, switches.size, pageHasOurName)) continue
                if (PermissionWizardRules.shouldToggleSwitch(stepType, false, effLabel)) {
                    if (toggleSwitchOn(sw)) { markWizardProgress(); return }
                }
            }
            return
        }

        // 小米后台弹出界面权限页：精准定位含「后台弹出」的开关行开启
        if (stepType == PermissionWizardRules.STEP_BG_POPUP) {
            for ((label, sw) in switches) {
                val rowText = rowLabelFor(sw)
                val combined = label + " " + rowText
                if (!combined.contains("后台弹出") && !combined.contains("后台启动")) continue
                if (sw.isChecked) {
                    synchronized(wizardStateLock) { wizardClickedKeys.add("step_done_flag:" + stepType) }
                    return
                }
                if (toggleSwitchOn(sw)) {
                    synchronized(wizardStateLock) { wizardClickedKeys.add("step_done_flag:" + stepType) }
                    markWizardProgress()
                    return
                }
            }
            return
        }

        // OEM autostart list: find row containing our app label and toggle its switch (already-checked counts as done).
        if (stepType == PermissionWizardRules.STEP_AUTOSTART) {
            for ((label, sw) in switches) {
                val rowLabel = if (label.isNotEmpty()) label else rowLabelFor(sw)
                if (!isSwitchForOurApp(label, rowLabel, switches.size, pageHasOurName)) continue
                val appRowLabel = if (PermissionWizardRules.isAppRowLabel(rowLabel)) rowLabel else findAncestorAppRowLabel(sw)
                val ours = PermissionWizardRules.isAppRowLabel(rowLabel) || PermissionWizardRules.isAppRowLabel(appRowLabel.orEmpty()) || appRowLabel != null
                if (!ours) continue
                if (sw.isChecked) {
                    synchronized(wizardStateLock) { wizardClickedKeys.add("step_done_flag:" + stepType) }
                    return
                }
                if (PermissionWizardRules.shouldToggleSwitch(stepType, false, rowLabel)) {
                    if (toggleSwitchOn(sw)) {
                        synchronized(wizardStateLock) { wizardClickedKeys.add("step_done_flag:" + stepType) }
                        markWizardProgress()
                        return
                    }
                }
            }
            clickAppRowOnce(textNodes)
            return
        }
    }

    private fun isSwitchForOurApp(ownLabel: String, rowLabel: String, switchCount: Int, pageHasOurName: Boolean): Boolean {
        if (ownLabel.contains("家庭守护") || rowLabel.contains("家庭守护")) return true
        // 详情页只有一个总开关且标题含本应用名时才允许按页面归属判断；列表页绝不动其他 App 的开关
        return switchCount == 1 && pageHasOurName
    }

    private fun wizardClickedSnapshot(): Set<String> = synchronized(wizardStateLock) { HashSet(wizardClickedKeys) }

    private fun findAncestorAppRowLabel(node: AccessibilityNodeInfo): String? {
        var cur: AccessibilityNodeInfo? = node.parent
        var depth = 0
        while (cur != null && depth < 4) {
            val texts = collectRowTexts(cur)
            val joined = texts.joinToString(" ")
            if (PermissionWizardRules.isAppRowLabel(joined)) return joined
            cur = cur?.parent
            depth++
        }
        return null
    }

    private fun clickAppRowOnce(textNodes: List<Pair<String, AccessibilityNodeInfo>>): Boolean {
        val appNode = textNodes.firstOrNull { PermissionWizardRules.isAppRowLabel(it.first) } ?: return false
        val key = "app_row_clicked:" + appNode.first.take(16)
        synchronized(wizardStateLock) {
            if (key in wizardClickedKeys) return false
        }
        if (clickNodeOrParent(appNode.second, 4)) {
            synchronized(wizardStateLock) { wizardClickedKeys.add(key) }
            markWizardProgress()
            return true
        }
        return false
    }

    private fun collectRowTexts(root: AccessibilityNodeInfo): List<String> {
        val out = ArrayList<String>()
        val st = ArrayList<AccessibilityNodeInfo>()
        st.add(root)
        var count = 0
        while (st.isNotEmpty() && count < 25) {
            val n = st.removeAt(st.size - 1)
            count++
            try {
                val t = n.text?.toString()?.trim().orEmpty()
                val cd = n.contentDescription?.toString()?.trim().orEmpty()
                val s = if (t.isNotEmpty()) t else cd
                if (s.isNotEmpty() && s.length <= 40) out.add(s)
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i)
                    if (c != null) st.add(c)
                }
            } catch (_: Exception) {}
        }
        return out
    }

    private fun rowLabelFor(switchNode: AccessibilityNodeInfo): String {
        val own = (switchNode.text ?: switchNode.contentDescription)?.toString()?.trim().orEmpty()
        if (own.isNotEmpty()) return own
        var cur: AccessibilityNodeInfo? = switchNode.parent
        var depth = 0
        while (cur != null && depth < 3) {
            val texts = collectRowTexts(cur)
            val nonSwitch = texts.filter { t -> PermissionWizardRules.isForbiddenLabel(t) || t.length > 1 }.joinToString(" ")
            if (nonSwitch.isNotBlank()) return nonSwitch
            cur = cur?.parent
            depth++
        }
        return ""
    }

    private fun toggleSwitchOn(sw: AccessibilityNodeInfo): Boolean {
        try { if (sw.isChecked) return false } catch (_: Exception) {}
        return try {
            if (sw.isClickable && sw.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            if (clickNodeOrParent(sw, 2, false)) return true
            // MIUI/ColorOS 自绘 Switch 常不吃 ACTION_CLICK，改用真实屏幕坐标手势点击开关位置
            gestureTapNode(sw)
        } catch (_: Exception) { gestureTapNode(sw) }
    }

    private fun gestureTapNode(node: AccessibilityNodeInfo): Boolean {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
            val r = android.graphics.Rect()
            node.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) return false
            val cx = r.centerX().toFloat()
            val cy = r.centerY().toFloat()
            val path = android.graphics.Path().apply { moveTo(cx, cy) }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, 140L)
            val gesture = android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) { false }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo, maxUp: Int, allowGestureFallback: Boolean = true): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var d = 0
        while (cur != null && d <= maxUp) {
            try {
                val lbl = (cur.text ?: cur.contentDescription)?.toString() ?: ""
                if (PermissionWizardRules.isForbiddenLabel(lbl)) return false
                if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            } catch (_: Exception) { break }
            cur = try { cur.parent } catch (_: Exception) { null }
            d++
        }
        return if (allowGestureFallback) gestureTapNode(node) else false
    }

    companion object {
        @Volatile var isConnected: Boolean = false
        @Volatile var permissionWizardRunning: Boolean = false
        @Volatile private var activeInstance: FamilyA11yService? = null

        private val wizardStateLock = Any()
        private val wizardHandleLock = Any()
        private val wizardDoneIds = LinkedHashSet<String>()
        private val wizardSkippedIds = LinkedHashSet<String>()
        @Volatile var wizardProgressText: String = ""
            private set
        private var wizardSteps: List<WizardStep> = emptyList()
        @Volatile private var wizardIndex: Int = 0
        @Volatile private var wizardStepStartMs: Long = 0L
        @Volatile private var wizardIntentIdx: Int = 0
        private val wizardClickedKeys = HashSet<String>()
        @Volatile private var wizardLastProgressMs: Long = 0L
        @Volatile private var wizardLastEventMs: Long = 0L

        private fun prepareWizardStepLocked(index: Int) {
            wizardIndex = index
            val now = System.currentTimeMillis()
            wizardStepStartMs = now
            wizardLastProgressMs = now
            wizardIntentIdx = 0
            wizardClickedKeys.clear()
        }

        private fun buildWizardSteps(ctx: Context): List<WizardStep> {
            val pkg = ctx.packageName
            val mfr = (Build.MANUFACTURER ?: "").lowercase()
            val adminComponent = ComponentName(pkg, "com.neubofy.veto.receiver.DeviceAdminReceiver")
            val adminIntent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)
            }
            val isMi = mfr.contains("xiaomi") || mfr.contains("redmi")
            val isOppo = mfr.contains("oppo") || mfr.contains("realme") || mfr.contains("oneplus")
            val isVivo = mfr.contains("vivo") || mfr.contains("iqoo")
            val isHw = mfr.contains("huawei") || mfr.contains("honor")

            val orderedAutoCn = ArrayList<ComponentName>()
            if (isMi) orderedAutoCn.add(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
            if (isOppo) orderedAutoCn.add(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"))
            if (isVivo) orderedAutoCn.add(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"))
            if (isHw) orderedAutoCn.add(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"))
            orderedAutoCn.add(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
            orderedAutoCn.add(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"))
            orderedAutoCn.add(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"))
            orderedAutoCn.add(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"))
            val pm = ctx.packageManager
            val autoIntents = orderedAutoCn.distinct().map { cn ->
                Intent(Intent.ACTION_MAIN).apply { component = cn }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }.filter { intent ->
                try { pm.resolveActivity(intent, 0) != null } catch (_: Exception) { false }
            }

            val steps = ArrayList<WizardStep>()
            steps.add(WizardStep(PermissionWizardRules.STEP_APP_PERMISSIONS, listOf(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
            ), timeoutMs = 11000L, label = "相机/麦克风/定位等应用权限"))
            steps.add(WizardStep(PermissionWizardRules.STEP_BATTERY, listOf(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            ), timeoutMs = 8000L, label = "电池优化白名单（后台不被清理）"))
            steps.add(WizardStep(PermissionWizardRules.STEP_DEVICE_ADMIN, listOf(adminIntent), timeoutMs = 8000L, label = "设备管理员激活"))
            steps.add(WizardStep(PermissionWizardRules.STEP_DND, listOf(
                Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            ), timeoutMs = 8000L, label = "勿扰权限（警报穿透静音）"))
            steps.add(WizardStep(PermissionWizardRules.STEP_OVERLAY, listOf(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg"))
            ), timeoutMs = 7000L, label = "悬浮窗权限（后台弹确认框）"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                steps.add(WizardStep(PermissionWizardRules.STEP_EXACT_ALARM, listOf(
                    Intent("android.settings.REQUEST_SCHEDULE_EXACT_ALARM", Uri.parse("package:$pkg"))
                ), timeoutMs = 7000L, label = "精确闹钟（定时唤醒自检）"))
            }
            if (autoIntents.isNotEmpty()) {
                steps.add(WizardStep(PermissionWizardRules.STEP_AUTOSTART, autoIntents, timeoutMs = 8500L, label = "厂商自启动权限"))
            }
            if (isMi) {
                val bgPopup = Intent().apply {
                    component = ComponentName("com.miui.securitycenter", "com.miui.permcenter.permissions.AppPermissionsEditorActivity")
                    putExtra("pkg_name", pkg)
                }
                steps.add(WizardStep(PermissionWizardRules.STEP_BG_POPUP, listOf(bgPopup), timeoutMs = 8000L, label = "小米后台弹出界面"))
            }
            return steps
        }

        /**
         * One-click auto-grant all permissions using accessibility to tap Allow / Activate and toggle switches.
         * Returns a user-facing status message.
         */
        /** 「检测开启项是否完成」专用：纯系统 API 查询，不跳任何页面、不弹权限框 */
        @JvmStatic
        fun buildPermissionReport(ctx: Context): String {
            val app = ctx.applicationContext ?: ctx
            fun line(ok: Boolean, name: String, note: String = ""): String =
                (if (ok) "✅ " else "❌ ") + name + (if (note.isNotEmpty()) "（$note）" else "")
            val pm = app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            val cam = app.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val mic = app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val loc = app.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val batt = pm.isIgnoringBatteryOptimizations(app.packageName)
            val admin = LockController.isAdminActive(app)
            val dnd = nm.isNotificationPolicyAccessGranted
            val overlay = Settings.canDrawOverlays(app)
            val notifOn = nm.areNotificationsEnabled()
            val a11yOn = isEnabledInSettings(app)
            val exactLine = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val am = app.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
                line(am.canScheduleExactAlarms(), "精确闹钟权限")
            } else "✅ 精确闹钟权限（本机系统版本默认允许，无需单独开）"
            val items = listOf(
                line(a11yOn && isConnected, "无障碍服务", if (!a11yOn) "未在设置开启" else if (!isConnected) "开关已开但服务未连接，重开一次" else "运行中"),
                line(cam && mic && loc, "相机/麦克风/定位核心权限", "相机${if (cam) "√" else "×"} 麦克风${if (mic) "√" else "×"} 定位${if (loc) "√" else "×"}"),
                line(batt, "电池优化白名单（后台保活）"),
                line(admin, "设备管理员激活"),
                line(dnd, "勿扰权限（警报穿透静音）"),
                line(overlay, "悬浮窗权限"),
                exactLine,
                line(notifOn, "系统通知权限", if (!notifOn) "被关闭时 Toast 与通知提示会被系统拦截" else "")
            )
            val passCount = items.count { it.startsWith("✅") }
            return "检测结果：$passCount/${items.size} 项已就绪\n\n" + items.joinToString("\n") +
                "\n\n注：厂商「自启动」开关系统不提供公开查询接口，可点「一键开启」由无障碍自动代开。"
        }

        private fun storeClearSummary(appCtx: Context) {
            try { FamilyStore.get(appCtx).putSetting("perm_wizard_last_summary", "") } catch (_: Exception) {}
        }

        @JvmStatic
        fun startOneClickPermissions(ctx: Context): String {
            val svc = activeInstance
            if (!isConnected || svc == null) {
                openA11ySettings(ctx)
                return "请先开启无障碍服务（设置→无障碍→已安装的服务→家庭守护安全辅助），开启后再点一键开启权限"
            }
            val appCtx = try { ctx.applicationContext ?: ctx } catch (_: Exception) { ctx }
            val steps = buildWizardSteps(appCtx)
            synchronized(wizardStateLock) {
                wizardSteps = steps
                wizardDoneIds.clear()
                wizardSkippedIds.clear()
                storeClearSummary(appCtx)
                prepareWizardStepLocked(0)
                wizardLastEventMs = 0L
                permissionWizardRunning = true
            }
            wizardProgressText = "权限队列启动（共 ${steps.size} 项，按顺序逐项打勾）"
            svc.lastWizardClassName = null
            svc.lastWizardPkg = null
            svc.lastWizardPollMs = 0L
            svc.mainHandler.post {
                if (permissionWizardRunning) {
                    try { svc.launchCurrentWizardStep() } catch (_: Exception) {}
                    svc.mainHandler.removeCallbacks(svc.wizardTickRunnable)
                    svc.mainHandler.postDelayed(svc.wizardTickRunnable, 600L)
                }
            }
            return "权限自动开启已启动：共 ${steps.size} 项按顺序自动开（已开的自动跳过打勾），每完成一项自动下一项，完成后自动回到本 App 进入建家庭"
        }

        fun componentFlat(ctx: Context): String =
            ComponentName(ctx.packageName, FamilyA11yService::class.java.name).flattenToString()

        fun isEnabledInSettings(ctx: Context): Boolean {
            val s = try {
                Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            } catch (_: Exception) { null } ?: return false
            val ours = componentFlat(ctx)
            return s.split(':').any { it.equals(ours, ignoreCase = true) }
        }

        /** Arm a 90-second window where accessibility auto-clicks "允许/始终允许" on permission dialogs. */
        fun armAutoGrantWindow(ctx: Context, seconds: Long = 90L) {
            FamilyStore.get(ctx).putSetting("a11y_auto_grant_until", (System.currentTimeMillis() + seconds * 1000L).toString())
        }

        /**
         * If WRITE_SECURE_SETTINGS was granted (e.g. via our ADB script), enable the accessibility service
         * directly through Settings.Secure without manual tapping. Returns true if enabled afterwards.
         */
        fun trySelfEnableViaSecureSettings(ctx: Context): Boolean {
            if (isEnabledInSettings(ctx)) return true
            if (!LockController.writeSecureSettingsGranted(ctx)) return false
            return try {
                val cur = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
                val ours = componentFlat(ctx)
                val list = if (cur.isBlank()) mutableListOf() else cur.split(':').filter { it.isNotBlank() }.toMutableList()
                if (list.none { it.equals(ours, ignoreCase = true) }) list.add(ours)
                val ok1 = Settings.Secure.putString(
                    ctx.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    list.joinToString(":")
                )
                val ok2 = Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                ok1 && ok2
            } catch (_: Exception) {
                false
            }
        }

        /** Open system accessibility settings page so the user can toggle if ADB/secure-setting auto-enable unavailable. */
        fun openA11ySettings(ctx: Context) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
        }

        /** Returns whether Android 13+ restricted settings may block manual toggling (installed via session installer). */
        fun needsRestrictedSettingsHint(ctx: Context): Boolean = Build.VERSION.SDK_INT >= 33 && !LockController.writeSecureSettingsGranted(ctx)
    }
}
