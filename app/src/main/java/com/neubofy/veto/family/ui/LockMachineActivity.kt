package com.neubofy.veto.family.ui

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.lock.LockController
import com.neubofy.veto.family.recovery.RecoveryManager
import com.neubofy.veto.family.recovery.RecoveryState
import kotlin.concurrent.thread

class LockMachineActivity : AppCompatActivity() {
    companion object {
        const val ACTION_RELEASE_LOCK = "com.neubofy.veto.family.ACTION_RELEASE_LOCK"
        @Volatile var isVisible: Boolean = false
            private set
        private var runningInstance: LockMachineActivity? = null
        fun finishIfRunning() {
            runningInstance?.runOnUiThread { runningInstance?.finishAndRemoveTask() }
        }
    }

    private lateinit var passInput: EditText
    private lateinit var statusText: TextView
    private lateinit var sessionText: TextView
    private lateinit var submitBtn: TextView
    private var cancelBtn: TextView? = null
    private lateinit var badgeText: TextView
    private lateinit var msgText: TextView
    private var contactText: TextView? = null
    private var unlockPanel: LinearLayout? = null
    @Volatile private var submitting = false
    private var hasSubmitFeedback = false
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val refreshRunner = object : Runnable {
        override fun run() {
            val store = FamilyStore.get(applicationContext)
            if (!store.isLocked) { finishAndRemoveTask(); return }
            lockIntoTask()
            renderSessionStatus()
            handler.postDelayed(this, 2000)
        }
    }

    private val releaseReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_RELEASE_LOCK) {
                runOnUiThread { finishAndRemoveTask() }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = FamilyStore.get(applicationContext)
        if (!store.isLocked) { finish(); return }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        // Android 8.1+ 用官方 setShowWhenLocked/setTurnScreenOn，比旧 window flag 更可靠
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        hideSystemUi()
        buildUi(store)
        renderSessionStatus()
        registerReceiver(releaseReceiver, IntentFilter(ACTION_RELEASE_LOCK), Context.RECEIVER_NOT_EXPORTED)
        lockIntoTask()
    }

    override fun onStart() {
        super.onStart()
        if (FamilyStore.get(applicationContext).isLocked) lockIntoTask()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (FamilyStore.get(applicationContext).isLocked) {
            hideSystemUi()
            lockIntoTask()
            renderSessionStatus()
        } else {
            finishAndRemoveTask()
        }
    }

    private fun hideSystemUi() {
        try {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        } catch (_: Exception) {}
    }

    private fun roundDark(color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radiusDp * resources.displayMetrics.density
        }

    private fun buildUi(store: FamilyStore) {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.BLACK)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(44), dp(24), dp(32))
        }

        // Red translucent status pill
        badgeText = TextView(this).apply {
            text = when (LockController.lockCapabilityLevel(this@LockMachineActivity)) {
                "DO" -> "已挂失 · Device Owner 防拆锁机中"
                "DA_ONLY" -> "已挂失 · 设备管理员锁屏保护（非 DO，退出本页受系统锁屏保护）"
                else -> "已挂失 · 未激活设备管理员（锁机防退出能力受限）"
            }
            setTextColor(Color.parseColor("#FF6961"))
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = roundDark(Color.parseColor("#33FF3B30"), 20f)
            setPadding(dp(16), dp(7), dp(16), dp(7))
        }
        root.addView(badgeText)

        root.addView(TextView(this).apply {
            text = "本机已丢失"
            setTextColor(Color.WHITE)
            textSize = 34f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            letterSpacing = 0.02f
            setPadding(0, dp(20), 0, dp(6))
        })

        root.addView(TextView(this).apply {
            text = "设备已进入防拆保护与现场追踪状态"
            setTextColor(Color.parseColor("#98989D"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        })

        // Dark info card: message + return phone
        val infoCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundDark(Color.parseColor("#1C1C1E"), 20f)
            setPadding(dp(20), dp(20), dp(20), dp(20))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        }
        infoCard.addView(TextView(this).apply {
            text = "失主留言"
            setTextColor(Color.parseColor("#98989D"))
            textSize = 12f
        })
        msgText = TextView(this).apply {
            text = store.lockMessage()
            setTextColor(Color.WHITE)
            textSize = 17f
            setLineSpacing(dp(3).toFloat(), 1.15f)
            setPadding(0, dp(8), 0, dp(14))
        }
        infoCard.addView(msgText)

        val phones = store.contactPhones()
        if (phones.isNotBlank()) {
            infoCard.addView(View(this).apply {
                setBackgroundColor(Color.parseColor("#2C2C2E"))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    topMargin = dp(4); bottomMargin = dp(14)
                }
            })
            infoCard.addView(TextView(this).apply {
                text = "归还联系电话"
                setTextColor(Color.parseColor("#98989D"))
                textSize = 12f
            })
        }
        val contactStr = phones.ifBlank { "请立即联系失主归还（酬谢）" }
        contactText = TextView(this).apply {
            text = contactStr
            setTextColor(Color.parseColor("#30D158"))
            textSize = if (phones.isNotBlank()) 26f else 18f
            setTypeface(null, Typeface.BOLD)
            setLineSpacing(dp(3).toFloat(), 1.1f)
            setPadding(0, if (phones.isNotBlank()) dp(6) else 0, 0, dp(4))
        }
        infoCard.addView(contactText)
        root.addView(infoCard)

        // 救援入口：Lock Task 只允许白名单包启动，这里与 LockController 的拨号器白名单配合，
        // 保证锁机状态仍可拨打紧急电话；任何情况下都不得禁用紧急呼叫。
        root.addView(TextView(this).apply {
            text = "紧急呼叫 110"
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = roundDark(Color.parseColor("#3A1D1D"), 12f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
            setOnClickListener {
                runCatching {
                    startActivity(Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:110")))
                }
            }
        })

        // Live tracking status line with green dot
        val liveRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(16))
        }
        liveRow.addView(View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.parseColor("#30D158"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { rightMargin = dp(8) }
        })
        liveRow.addView(TextView(this).apply {
            text = "位置与现场影像持续同步中"
            setTextColor(Color.parseColor("#98989D"))
            textSize = 13f
        })
        root.addView(liveRow)

        statusText = TextView(this).apply {
            text = "追踪保护运行中"
            setTextColor(Color.parseColor("#30D158"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(statusText)

        sessionText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#D1D1D6"))
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1.1f)
            setPadding(dp(8), 0, dp(8), dp(14))
        }
        root.addView(sessionText)

        // Apple dark card containing unlock toggle & credential row
        val unlockCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundDark(Color.parseColor("#1C1C1E"), 20f)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val togglePanelBtn = TextView(this).apply {
            text = "专用恢复密码解锁（需家人批准）"
            textSize = 15f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = roundDark(Color.parseColor("#2C2C2E"), 12f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            setOnClickListener {
                val p = unlockPanel ?: return@setOnClickListener
                val show = p.visibility != View.VISIBLE
                p.visibility = if (show) View.VISIBLE else View.GONE
                if (show) passInput.requestFocus()
            }
        }
        unlockCard.addView(togglePanelBtn)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.VISIBLE
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        passInput = EditText(this).apply {
            hint = "输入本机专用恢复密码"
            setHintTextColor(Color.parseColor("#8E8E93"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50)).apply { bottomMargin = dp(10) }
            background = roundDark(Color.parseColor("#2C2C2E"), 10f)
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        submitBtn = TextView(this).apply {
            text = "提交解锁申请"
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minHeight = dp(50)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            background = roundDark(Color.parseColor("#0A84FF"), 12f)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setOnClickListener { submitRecoveryUnlock() }
        }
        panel.addView(passInput)
        panel.addView(submitBtn)
        passInput.setOnEditorActionListener { _, _, _ -> submitRecoveryUnlock(); true }

        cancelBtn = TextView(this).apply {
            text = "取消本次申请"
            textSize = 14f
            setTextColor(Color.parseColor("#FF9F0A"))
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
            background = roundDark(Color.parseColor("#2C2C2E"), 12f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener {
                val msg = RecoveryManager.get(applicationContext).cancelPendingRequest()
                statusText.text = msg
                statusText.setTextColor(Color.parseColor("#FF9F0A"))
                hasSubmitFeedback = true
                renderSessionStatus()
            }
        }
        panel.addView(cancelBtn)
        unlockCard.addView(panel)
        unlockPanel = panel
        root.addView(unlockCard)

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun submitRecoveryUnlock() {
        val pass = passInput.text.toString()
        passInput.setText("")
        if (submitting) return
        if (pass.isEmpty()) {
            statusText.setTextColor(Color.parseColor("#FF9F0A"))
            statusText.text = "请输入本机专用恢复密码"
            return
        }
        submitting = true
        submitBtn.isEnabled = false
        submitBtn.alpha = 0.6f
        // 120k PBKDF2 必须放工作线程，不能阻塞主线程
        thread(start = true) {
            val msg = try {
                RecoveryManager.get(applicationContext).submitRecoveryPassword(pass)
            } catch (e: Exception) {
                "提交失败：" + (e.message ?: "未知错误")
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                submitting = false
                submitBtn.isEnabled = true
                submitBtn.alpha = 1f
                hasSubmitFeedback = true
                statusText.text = msg
                statusText.setTextColor(Color.parseColor("#D1D1D6"))
                renderSessionStatus()
            }
        }
    }

    private fun renderSessionStatus() {
        if (!::sessionText.isInitialized) return
        val rm = RecoveryManager.get(applicationContext)
        val s = rm.currentSession()
        val now = System.currentTimeMillis()
        cancelBtn?.visibility = if (s.state == RecoveryState.UNLOCK_REQUEST_PENDING) View.VISIBLE else View.GONE
        sessionText.text = when {
            !rm.hasRecoveryPassword() -> "本机未设置专用恢复密码，请联系其他家庭成员远程解锁"
            s.state == RecoveryState.UNLOCK_REQUEST_PENDING -> {
                val remainSec = maxOf(0L, (s.expiresAtMs - now) / 1000L)
                val waitedSec = maxOf(0L, (now - s.createdAtMs) / 1000L)
                "解锁申请等待家人批准中（剩余约 ${remainSec / 60} 分钟，已等待 ${waitedSec} 秒）\n批准进度：需 1 名其他成员批准 · 拒绝成员数：${s.rejections.size} · 剩余约 ${remainSec} 秒"
            }
            s.state == RecoveryState.UNLOCK_REQUEST_APPROVED -> "已获 ${s.approvedBy} 批准，正在执行解锁…"
            s.state == RecoveryState.UNLOCK_EXECUTED -> "解锁已执行"
            s.state == RecoveryState.RECOVERY_PASSWORD_VERIFIED -> "恢复密码已验证，正在提交解锁申请…"
            s.lastOutcome == "EXPIRED" -> "解锁申请已超时（未获家人批准），请重新提交或联系家人远程解锁"
            s.lastOutcome == "CANCELLED" -> "本次解锁申请已取消，可重新提交或联系家人远程解锁"
            s.lastOutcome == "WRONG_PASSWORD" -> "恢复密码错误，请重新输入"
            else -> "本机不会自行解锁：输入专用恢复密码仅提交申请，需任一其他家庭成员批准后解锁"
        }
        if (!hasSubmitFeedback) {
            if (!rm.hasRecoveryPassword()) {
                statusText.text = "未设置本机专用恢复密码，请联系家人远程解锁"
                statusText.setTextColor(Color.parseColor("#FF9F0A"))
            } else {
                statusText.text = "追踪保护运行中 · 专用恢复密码可申请远程解锁"
            }
        }
    }

    private fun lockIntoTask() {
        if (!FamilyStore.get(applicationContext).isLocked) return
        try {
            val dpm = getSystemService(DevicePolicyManager::class.java)
            if (LockController.isDeviceOwner(this) || (dpm != null && dpm.isLockTaskPermitted(packageName))) {
                val am = getSystemService(ActivityManager::class.java)
                if (am != null && am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_LOCKED) startLockTask()
            }
        } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        isVisible = true
        runningInstance = this
        hideSystemUi()
        lockIntoTask()
        val store = FamilyStore.get(applicationContext)
        msgText.text = store.lockMessage()
        val phones = store.contactPhones()
        contactText?.text = phones.ifBlank { "请立即联系失主归还（酬谢）" }
        renderSessionStatus()
        handler.removeCallbacks(refreshRunner)
        handler.post(refreshRunner)
    }

    override fun onPause() {
        isVisible = false
        handler.removeCallbacks(refreshRunner)
        super.onPause()
    }

    override fun onDestroy() {
        if (runningInstance === this) runningInstance = null
        try { unregisterReceiver(releaseReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemUi()
            lockIntoTask()
        } else if (FamilyStore.get(applicationContext).isLocked) {
            // Another window stole focus over the lock screen (e.g. overlay/power menu): re-assert lock task
            handler.postDelayed({ lockIntoTask(); hideSystemUi() }, 120L)
        }
    }

    override fun onBackPressed() {
        // Locked: back button disabled while locked
        if (!FamilyStore.get(applicationContext).isLocked) super.onBackPressed()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // In lock machine state ALWAYS swallow volume/app-switch keys so no volume slider or recents UI appears,
        // whether siren is ringing or in silent-tracking mode.
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_MUTE || keyCode == KeyEvent.KEYCODE_APP_SWITCH
        ) {
            if (FamilyStore.get(applicationContext).isSirenOn) {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
                } catch (_: Exception) {}
            }
            lockIntoTask()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (!FamilyStore.get(applicationContext).isLocked) return super.onKeyUp(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_MUTE || keyCode == KeyEvent.KEYCODE_APP_SWITCH
        ) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private object SirenPlayingCheck {
        fun isPlaying(): Boolean = com.neubofy.veto.family.lock.SirenService.playing
    }
}
