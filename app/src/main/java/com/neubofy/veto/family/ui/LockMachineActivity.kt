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
    private lateinit var msgText: TextView
    private var contactText: TextView? = null
    private var unlockPanel: LinearLayout? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val refreshRunner = object : Runnable {
        override fun run() {
            val store = FamilyStore.get(applicationContext)
            if (!store.isLocked) { finishAndRemoveTask(); return }
            lockIntoTask()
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
        hideSystemUi()
        buildUi(store)
        registerReceiver(releaseReceiver, IntentFilter(ACTION_RELEASE_LOCK), Context.RECEIVER_NOT_EXPORTED)
        lockIntoTask()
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
        val badge = TextView(this).apply {
            text = "已挂失 · 远程锁定中"
            setTextColor(Color.parseColor("#FF6961"))
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = roundDark(Color.parseColor("#33FF3B30"), 20f)
            setPadding(dp(16), dp(7), dp(16), dp(7))
        }
        root.addView(badge)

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

        // Apple dark card containing unlock toggle & credential row
        val unlockCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundDark(Color.parseColor("#1C1C1E"), 20f)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val togglePanelBtn = TextView(this).apply {
            text = "家庭成员解锁"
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
            hint = "输入家庭口令"
            setHintTextColor(Color.parseColor("#8E8E93"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50)).apply { bottomMargin = dp(10) }
            background = roundDark(Color.parseColor("#2C2C2E"), 10f)
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val okBtn = TextView(this).apply {
            text = "解锁"
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minHeight = dp(50)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            background = roundDark(Color.parseColor("#0A84FF"), 12f)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setOnClickListener { tryLocalUnlock() }
        }
        panel.addView(passInput)
        panel.addView(okBtn)
        passInput.setOnEditorActionListener { _, _, _ -> tryLocalUnlock(); true }
        unlockCard.addView(panel)
        unlockPanel = panel
        root.addView(unlockCard)

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun tryLocalUnlock() {
        val store = FamilyStore.get(applicationContext)
        val pass = passInput.text.toString()
        if (pass.isEmpty()) return
        when (val r = store.verifyPasscodeLocal(pass)) {
            is com.neubofy.veto.family.core.PasscodeGate.Result.Success -> {
                LockController.unlock(applicationContext, byLocal = true)
                finishAndRemoveTask()
            }
            is com.neubofy.veto.family.core.PasscodeGate.Result.Frozen -> {
                statusText.setTextColor(Color.parseColor("#FF6961"))
                statusText.text = "输入错误次数过多，请 ${r.remainSeconds} 秒后重试"
            }
            is com.neubofy.veto.family.core.PasscodeGate.Result.Wrong -> {
                statusText.setTextColor(Color.parseColor("#FF6961"))
                statusText.text = "口令错误，连续输错将延长冷却"
            }
            else -> {}
        }
        passInput.text.clear()
    }

    private fun lockIntoTask() {
        try {
            val dpm = getSystemService(DevicePolicyManager::class.java)
            if (dpm != null && dpm.isLockTaskPermitted(packageName)) {
                val am = getSystemService(ActivityManager::class.java)
                if (am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_LOCKED) startLockTask()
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
