package com.neubofy.veto.family.ui

import com.neubofy.veto.family.a11y.FamilyA11yService
import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.neubofy.veto.family.core.*
import com.neubofy.veto.family.lock.LockController
import com.neubofy.veto.family.net.RelayManager
import com.neubofy.veto.family.net.RelayUrlRules
import com.neubofy.veto.family.recovery.RecoveryManager
import com.neubofy.veto.family.net.NearbyDevice
import com.neubofy.veto.family.outbound.OutboundNotifiers
import com.neubofy.veto.family.service.FamilyLinkService
import com.neubofy.veto.family.triggers.TriggerCoordinator
import com.neubofy.veto.ui.MainActivity
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class FamilyActivity : AppCompatActivity() {
    private lateinit var store: FamilyStore
    private lateinit var engine: FamilyEngine
    private val uiHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var headerSub: TextView
    private lateinit var headerPill: TextView
    private val tabPanels = ArrayList<View>()
    private var currentTab = 0
    private lateinit var devicesBox: LinearLayout
    private lateinit var familyBox: LinearLayout
    private lateinit var feedBox: LinearLayout
    private lateinit var settingsBox: LinearLayout
    private var wizardContainer: LinearLayout? = null
    private var devicesListBox: LinearLayout? = null
    private var inboxBox: LinearLayout? = null
    private var lastInboxSignature = ""
    private var evidenceTitleTv: TextView? = null
    private var evidenceItemsBox: LinearLayout? = null
    private var auditBox: LinearLayout? = null
    private var lastFeedRefresh = 0L
    private var nearbyBox: LinearLayout? = null
    @Volatile private var nearPairBusy = false

    private val qrScanLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            val code = res.data?.getStringExtra("qr_text")
            if (!code.isNullOrBlank()) promptJoinFamily(prefillCode = code)
        }
    }

    private val runtimePermsLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        // After foreground permissions resolved, request background location separately on Q+ (Android disallows batching with foreground)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            bgLocLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        toast("权限申请结果已返回，可在「立即体检」查看缺项")
    }

    private val bgLocLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        toast("后台定位设置结果：" + TriggerCoordinator.get(this).runDoctorReport().contains("【异常】").let { if (it) "部分权限仍需在系统设置确认" else "已就绪" })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = FamilyStore.get(this)
        engine = FamilyEngine.get(this)
        if (LockPolicyRules.shouldRedirectActivity(store.isLocked, isLockActivity = false)) {
            LockController.launchLockScreen(this)
            finish()
            return
        }
        FamilyLinkService.start(this)
        LockController.applyBaseAntiTamper(this)
        LockController.applyLockScreenOwnerInfo(this)

        window.statusBarColor = AppleStyle.BG_GROUPED
        window.navigationBarColor = AppleStyle.BG_GROUPED
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        buildRoot()
        switchTab(0)
        uiHandler.post(refreshLoop)
        handleInviteIntent(intent)
        handleRecoveryInboxIntent(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (this::store.isInitialized && LockPolicyRules.shouldRedirectActivity(store.isLocked, isLockActivity = false)) {
            LockController.launchLockScreen(this)
            finish()
            return
        }
        handleInviteIntent(intent)
        handleRecoveryInboxIntent(intent)
    }

    private fun handleRecoveryInboxIntent(intent: android.content.Intent?) {
        if (intent == null || !this::store.isInitialized || store.isLocked) return
        val b = intent.getBooleanExtra("open_recovery_inbox", false)
        val s = try { intent.getStringExtra("open_recovery_inbox") == "1" } catch (_: Exception) { false }
        if (b || s) {
            switchTab(0)
            toast("家人解锁审批卡位于「设备互助」页顶部，可批准或拒绝申请")
            intent.removeExtra("open_recovery_inbox")
        }
    }

    private fun handleInviteIntent(intent: android.content.Intent?) {
        if (store.isLocked) return
        val code = intent?.getStringExtra("invite_code")?.trim().orEmpty()
        if (code.isNotEmpty()) {
            val ip = intent?.getStringExtra("invite_ip")?.trim().orEmpty()
            window.decorView.postDelayed({ promptJoinFamily(code, ip) }, 350L)
        }
    }

    override fun onResume() {
        super.onResume()
        FamilyLinkService.start(this)
        if (currentFocus !is EditText) rebuildWizard()
        rebuildCurrentTab()
        uiHandler.removeCallbacks(locRefreshRunner)
        uiHandler.postDelayed(locRefreshRunner, 12_000L)
        uiHandler.removeCallbacks(nearbyRunnable)
        uiHandler.post(nearbyRunnable)
    }

    private fun showPermissionReportDialog() {
        com.neubofy.veto.family.permissions.PermissionCenterActivity.start(this)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(locRefreshRunner)
        uiHandler.removeCallbacks(nearbyRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(nearbyRunnable)
        uiHandler.removeCallbacksAndMessages(null)
        nearbyBox = null
        scope.cancel()
        super.onDestroy()
    }

    private val refreshLoop = object : Runnable {
        override fun run() {
            if (this@FamilyActivity::headerSub.isInitialized) {
                headerSub.text = statusLine()
                updateHeaderPill()
            if (currentTab == 0 && inboxBox != null) refreshInboxBox(force = false)
            }
            val now = System.currentTimeMillis()
            if (currentTab == 2 && now - lastFeedRefresh > 8000L) {
                lastFeedRefresh = now
                refreshEvidenceAndAudit()
            }
            uiHandler.postDelayed(this, 2500L)
        }
    }

    /** 12s local refresh: never rebuilds when an EditText has focus or soft keyboard is visible. */
    private val locRefreshRunner = object : Runnable {
        override fun run() {
            if (currentTab == 0 && currentFocus !is EditText && !isSoftKeyboardVisible()) {
                buildDevicesList()
            }
            uiHandler.postDelayed(this, 12_000L)
        }
    }

    /** 4s nearby-phone auto refresh: only on Family tab, when idle and nearbyBox is alive. */
    private val nearbyRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && currentTab == 1 && !nearPairBusy && nearbyBox != null) {
                refreshNearbyDevices(false)
            }
            uiHandler.postDelayed(this, 4_000L)
        }
    }

    private fun isSoftKeyboardVisible(): Boolean {
        try {
            val content = findViewById<View>(android.R.id.content) ?: return false
            val rect = android.graphics.Rect()
            content.getWindowVisibleDisplayFrame(rect)
            val diff = content.rootView.height - rect.height()
            if (diff > dp(120)) return true
        } catch (_: Exception) {}
        return false
    }

    private fun statusLine(): String {
        val doStr = if (LockController.isDeviceOwner(this)) "DO已激活" else "DO未激活"
        val ts = engine.tailscaleIp() ?: "无Tailscale"
        val fam = if (store.isInFamily()) store.familyName() else "未加入家庭(本机独立)"
        return "v1.1.0 | $doStr | 端口 ${engine.serverPort} | $fam"
    }

    private fun updateHeaderPill() {
        val locked = store.isLocked
        val doOk = LockController.isDeviceOwner(this)
        if (locked) {
            headerPill.text = "挂失追踪中"
            headerPill.setTextColor(AppleStyle.RED_TEXT)
            headerPill.background = AppleStyle.roundRect(this, AppleStyle.TINT_RED_BG, 20f)
        } else if (doOk) {
            headerPill.text = "DO 防拆守护中"
            headerPill.setTextColor(AppleStyle.GREEN_TEXT)
            headerPill.background = AppleStyle.roundRect(this, AppleStyle.TINT_GREEN_BG, 20f)
        } else {
            headerPill.text = "基础守护中"
            headerPill.setTextColor(AppleStyle.BLUE_TEXT)
            headerPill.background = AppleStyle.roundRect(this, AppleStyle.TINT_BLUE_BG, 20f)
        }
    }

    private lateinit var tabViews: Array<TextView?>

    private fun buildRoot() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppleStyle.BG_GROUPED)
            fitsSystemWindows = true
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppleStyle.BG_GROUPED)
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = "家庭守护"
            setTextColor(AppleStyle.LABEL)
            textSize = 28f
            letterSpacing = 0.01f
            setTypeface(Typeface.create("sans-serif", Typeface.NORMAL), Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        headerPill = AppleStyle.makeBadge(this, "守护中", AppleStyle.TINT_GREEN_BG, AppleStyle.GREEN_TEXT)
        titleRow.addView(headerPill)
        header.addView(titleRow)

        headerSub = TextView(this).apply {
            text = statusLine()
            setTextColor(AppleStyle.LABEL_SECONDARY)
            textSize = 12.5f
            setLineSpacing(dp(2).toFloat(), 1.1f)
            setPadding(0, dp(6), 0, 0)
        }
        header.addView(headerSub)
        root.addView(header)
        updateHeaderPill()

        // Apple Segmented Control
        val segTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.CONTROL_GRAY, 10f)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(dp(16), dp(4), dp(16), dp(8))
            layoutParams = lp
        }
        val names = listOf("设备互助", "家庭邀请", "清单证据", "设置体检")
        tabViews = arrayOfNulls(names.size)
        names.forEachIndexed { idx, name ->
            val tv = TextView(this).apply {
                text = name
                textSize = 12.5f
                gravity = Gravity.CENTER
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
                setOnClickListener { switchTab(idx) }
            }
            tabViews[idx] = tv
            segTrack.addView(tv)
        }
        root.addView(segTrack)

        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        tabPanels.clear()
        for (i in 0 until 4) {
            val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4), 0, dp(40))
            }
            scroll.addView(box)
            container.addView(scroll)
            tabPanels.add(scroll)
            when (i) {
                0 -> devicesBox = box
                1 -> familyBox = box
                2 -> feedBox = box
                3 -> {
                    settingsBox = box
                    buildSettingsPanel(box)
                }
            }
        }
        root.addView(container)
        setContentView(root)
    }

    private fun switchTab(idx: Int) {
        currentTab = idx
        tabPanels.forEachIndexed { i, v -> v.visibility = if (i == idx) View.VISIBLE else View.GONE }
        tabViews.forEachIndexed { i, tv ->
            tv?.apply {
                if (i == idx) {
                    background = AppleStyle.roundRect(this@FamilyActivity, Color.WHITE, 8f)
                    elevation = dp(2).toFloat()
                    setTextColor(AppleStyle.LABEL)
                    setTypeface(AppleStyle.MEDIUM_TYPEFACE, Typeface.BOLD)
                } else {
                    background = null
                    elevation = 0f
                    setTextColor(AppleStyle.LABEL_SECONDARY)
                    typeface = AppleStyle.MEDIUM_TYPEFACE
                }
            }
        }
        rebuildCurrentTab()
    }

    private fun rebuildCurrentTab() {
        when (currentTab) {
            0 -> buildDevicesList()
            1 -> buildFamilyPanel()
            2 -> buildFeedList()
            3 -> rebuildSettingsPanel()
        }
    }

    // ---------------- Helpers for programmatic UI (Apple Inset Grouped) ----------------
    private fun card(parent: LinearLayout): LinearLayout {
        val c = AppleStyle.makeCard(this)
        parent.addView(c)
        return c
    }

    private fun groupHeader(parent: LinearLayout, text: String): TextView {
        val t = TextView(this).apply {
            this.text = text
            textSize = 12.5f
            setTextColor(AppleStyle.LABEL_SECONDARY)
            typeface = AppleStyle.MEDIUM_TYPEFACE
            setPadding(dp(20), dp(4), dp(16), dp(6))
        }
        parent.addView(t)
        return t
    }

    private fun titleText(p: LinearLayout, s: String, size: Float = 17f, color: Int = AppleStyle.LABEL): TextView {
        val t = TextView(this).apply {
            text = s
            textSize = size
            setTextColor(color)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, dp(4))
        }
        p.addView(t)
        return t
    }

    private fun bodyText(p: LinearLayout, s: String, size: Float = 13.5f, color: Int = AppleStyle.LABEL_SECONDARY): TextView {
        val t = TextView(this).apply {
            text = s
            textSize = size
            setTextColor(color)
            setLineSpacing(dp(2).toFloat(), 1.15f)
            setPadding(0, dp(2), 0, dp(6))
        }
        p.addView(t)
        return t
    }

    private fun infoBox(p: LinearLayout, text: String, size: Float = 12.5f, color: Int = AppleStyle.LABEL): TextView {
        val t = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            setLineSpacing(dp(2).toFloat(), 1.15f)
            background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.BG_GROUPED, 10f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextIsSelectable(true)
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, dp(4), 0, dp(8))
            layoutParams = lp
        }
        p.addView(t)
        return t
    }

    private fun btnRow(p: LinearLayout): AppleFlowLayout {
        val row = AppleFlowLayout(this)
        row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(2)
        }
        p.addView(row)
        return row
    }

    private fun btn(
        row: ViewGroup,
        label: String,
        style: AppleStyle.BtnStyle = AppleStyle.BtnStyle.PRIMARY,
        fullWidth: Boolean = false,
        onClick: () -> Unit
    ): Button {
        val b = AppleStyle.makeButton(this, label, style, onClick)
        row.addView(b)
        if (fullWidth) b.layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT
        return b
    }

    private fun twoBtnRow(
        p: LinearLayout,
        l1: String, s1: AppleStyle.BtnStyle, c1: () -> Unit,
        l2: String, s2: AppleStyle.BtnStyle, c2: () -> Unit
    ) {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4); bottomMargin = dp(4)
            }
        }
        p.addView(r)
        val b1 = btn(r, l1, s1, onClick = c1)
        b1.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(4) }
        val b2 = btn(r, l2, s2, onClick = c2)
        b2.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(4) }
    }

    private fun caption(p: LinearLayout, s: String) {
        p.addView(TextView(this).apply {
            text = s
            textSize = 12f
            setTextColor(AppleStyle.LABEL_TERTIARY)
            typeface = AppleStyle.MEDIUM_TYPEFACE
            setPadding(0, dp(8), 0, dp(2))
        })
    }

    private fun input(p: LinearLayout, hint: String, value: String = "", numeric: Boolean = false, password: Boolean = false): EditText {
        val e = AppleStyle.makeInput(this, hint, value, numeric, password)
        p.addView(e)
        return e
    }

    private fun stepHeader(p: LinearLayout, title: String, badgeText: String, ok: Boolean) {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(2))
        }
        p.addView(r)
        r.addView(TextView(this).apply {
            text = title
            textSize = 15.5f
            setTextColor(AppleStyle.LABEL)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        r.addView(AppleStyle.makeBadge(
            this, badgeText,
            if (ok) AppleStyle.TINT_GREEN_BG else AppleStyle.TINT_ORANGE_BG,
            if (ok) AppleStyle.GREEN_TEXT else AppleStyle.ORANGE_TEXT
        ))
    }

    private fun dp(v: Int): Int = AppleStyle.dp(this, v)

    private fun toast(msg: String) {
        uiHandler.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    private fun runIo(block: suspend () -> String) {
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                try { block() } catch (e: Exception) { "执行失败：" + (e.message ?: e.javaClass.simpleName) }
            }
            toast(res)
        }
    }

    private fun fmtTime(ts: Long): String =
        if (ts <= 0) "从未" else SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(ts))

    // ---------------- Simple 3-step onboarding (everything in one APK) ----------------
    private fun rebuildWizard() {
        val wc = wizardContainer ?: return
        wc.removeAllViews()
        buildSimpleSetupWizard(wc)
    }

    private fun buildSimpleSetupWizard(wizardParent: LinearLayout) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val camOk = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val locOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val battOk = pm.isIgnoringBatteryOptimizations(packageName)
        val corePermsOk = camOk && micOk && locOk && battOk
        val passSet = store.passMeta().third > 0L
        val inFam = store.isInFamily()

        val w = card(wizardParent)
        val summary = store.getSetting("selfcheck_summary", "首次自检进行中…")
        val ready = com.neubofy.veto.family.core.PolicyRules.isBasicOnboardingComplete(corePermsOk, passSet, inFam)

        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        w.addView(headRow)
        headRow.addView(TextView(this).apply {
            text = "装机自检与极简配置"
            textSize = 17f
            setTextColor(AppleStyle.LABEL)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        headRow.addView(AppleStyle.makeBadge(
            this,
            if (ready) "已就绪" else "配置向导",
            if (ready) AppleStyle.TINT_GREEN_BG else AppleStyle.TINT_BLUE_BG,
            if (ready) AppleStyle.GREEN_TEXT else AppleStyle.BLUE_TEXT
        ))

        val detailTv = TextView(this).apply {
            text = "自检摘要：$summary\n相机权限：${if (camOk) "已授权" else "未授权"} · 麦克风：${if (micOk) "已授权" else "未授权"} · 定位：${if (locOk) "已授权" else "未授权"} · 电池白名单：${if (battOk) "已加入" else "未加入"}"
            textSize = 12f
            setTextColor(AppleStyle.LABEL_SECONDARY)
            setLineSpacing(dp(2).toFloat(), 1.15f)
            visibility = if (ready) View.GONE else View.VISIBLE
        }
        infoBox(w, "自检摘要：$summary", 12.5f, AppleStyle.LABEL_SECONDARY)
        w.addView(detailTv.apply {
            visibility = View.GONE
            background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.BG_GROUPED, 10f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextIsSelectable(true)
        })

        if (ready) {
            // Refined green ready banner
            val banner = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.TINT_GREEN_BG, 12f)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6); bottomMargin = dp(6)
                }
            }
            banner.addView(TextView(this).apply {
                text = "✓"
                textSize = 20f
                setTextColor(AppleStyle.GREEN_TEXT)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 0, dp(10), 0)
            })
            banner.addView(TextView(this).apply {
                text = "权限、家庭口令、家庭连接三步已全部就绪。后台自动防盗运行中，丢机时直接在本页点目标手机的「挂失锁机」。"
                textSize = 13.5f
                setTextColor(AppleStyle.GREEN_TEXT)
                setLineSpacing(dp(2).toFloat(), 1.15f)
            })
            w.addView(banner)

            val rr = btnRow(w)
            btn(rr, "邀请家人 / 管理成员", AppleStyle.BtnStyle.PRIMARY) { switchTab(1) }
            btn(rr, "重新自检", AppleStyle.BtnStyle.NEUTRAL) {
                com.neubofy.veto.family.core.AutoBootstrap.runAsync(this) {
                    rebuildWizard()
                    buildDevicesList()
                }
                toast("正在重新自检…")
            }
            val dr = btnRow(w)
            btn(dr, "查看 / 收起自检详情", AppleStyle.BtnStyle.TINTED_BLUE, fullWidth = true) {
                detailTv.visibility = if (detailTv.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
            return
        }

        // Step 1 —— Phase 1 九大类权限中心（手动授权 + 实时检测）
        val nineStats = try {
            val states = com.neubofy.veto.family.permissions.PermissionCatalog.evaluateAll(this)
            com.neubofy.veto.family.permissions.PermissionPolicyEngine.computeReadyStats(states)
        } catch (_: Exception) { Pair(0, 9) }
        stepHeader(w, "第1步 · 九大类权限管理", "已就绪 ${nineStats.first}/${nineStats.second}", nineStats.first == nineStats.second)
        btn(btnRow(w), "九大类权限管理（去系统开启）", AppleStyle.BtnStyle.SUCCESS, fullWidth = true) {
            com.neubofy.veto.family.permissions.PermissionCenterActivity.start(this@FamilyActivity)
        }
        btn(btnRow(w), "检测开启项是否完成", AppleStyle.BtnStyle.TINTED_BLUE, fullWidth = true) {
            showPermissionReportDialog()
        }
        bodyText(w, "说明：所有权限均由你本人在系统弹窗或系统设置页手动开启（不做无障碍代点、不静默授权）；无障碍也请手动进系统设置开启。进入九大类管理页可查看每项实时状态并手动授权。", 13f)
        detailTv.visibility = View.GONE
        w.addView(AppleStyle.makeSeparator(this))
        // Step 2
        stepHeader(w, "第2步 · 本机名字与家庭口令", if (passSet) "口令已设" else "待设口令", passSet)
        val nameEt = input(w, "这台手机叫什么（家人看到的名字）", store.deviceName())
        val passEt = input(w, if (passSet) "家庭口令已设置（留空=不修改；输入则更新）" else "输入家庭口令（至少4位，解锁锁机用）")
        btn(btnRow(w), "保存名称与口令", AppleStyle.BtnStyle.PRIMARY, fullWidth = true) {
            store.setDeviceName(nameEt.text.toString().trim().ifBlank { store.deviceName() })
            val np = passEt.text.toString().trim()
            if (np.isNotBlank()) {
                if (np.length < 4) { toast("口令至少4位"); return@btn }
                store.changePasscodeLocal(np)
                val meta = store.passMeta()
                store.activeMembers().keys.filter { it != store.myMemberId() }.forEach { m ->
                    engine.sendCommand(m, "set_pass_hash", mapOf("salt" to meta.first, "hash" to meta.second, "ts" to meta.third.toString()))
                }
            }
            toast("已保存")
            rebuildWizard()
            buildDevicesList()
        }

        w.addView(AppleStyle.makeSeparator(this))
        // Step 3
        stepHeader(w, "第3步 · 加入家庭", if (inFam) "已加入" else "待创建/加入", inFam)
        bodyText(w, if (inFam) "当前家庭：「${store.familyName()}」。可继续邀请其他家人设备加入。" else "第一台手机点创建，其余手机扫家人二维码或粘贴邀请码加入。", 13f)
        val s3r = btnRow(w)
        if (!inFam) {
            btn(s3r, "创建家庭", AppleStyle.BtnStyle.SUCCESS) {
                val np = passEt.text.toString().trim()
                val usePass = when {
                    np.length >= 4 -> np
                    passSet -> null // keep existing passcode
                    else -> { toast("请先在第2步输入4位以上家庭口令"); return@btn }
                }
                if (usePass != null) store.createFamily("我的家庭", usePass)
                else {
                    store.createFamilyKeepPasscode("我的家庭")
                }
                rebuildWizard()
                buildDevicesList()
                if (store.isInFamily()) showInviteDialog()
            }
            btn(s3r, "扫码加入家人", AppleStyle.BtnStyle.PRIMARY) { qrScanLauncher.launch(Intent(this, QrScanActivity::class.java)) }
            btn(s3r, "粘贴邀请码加入", AppleStyle.BtnStyle.TINTED_BLUE) { promptJoinFamily() }
        } else {
            btn(s3r, "生成邀请二维码给家人", AppleStyle.BtnStyle.SUCCESS, fullWidth = true) { showInviteDialog() }
            btn(s3r, "扫码加入其他家庭", AppleStyle.BtnStyle.PRIMARY) { qrScanLauncher.launch(Intent(this, QrScanActivity::class.java)) }
            btn(s3r, "粘贴邀请码加入", AppleStyle.BtnStyle.TINTED_BLUE) { promptJoinFamily() }
        }
        bodyText(w, "提示：同一 Wi-Fi 下手机之间自动直连；出门在外互控时家人手机都装 Tailscale 登同一账号即可，不影响局域网。", 11.5f)
    }

    // ---------------- Tab 0: Devices ----------------
    @SuppressLint("SetTextI18n")
    private fun buildDevicesList() {
        val wc = wizardContainer
        if (wc == null || wc.parent == null) {
            devicesBox.removeAllViews()
            val newWizard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            wizardContainer = newWizard
            devicesBox.addView(newWizard)
            buildSimpleSetupWizard(newWizard)

            val dl = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            devicesListBox = dl
            devicesBox.addView(dl)
        }
        val targetBox = devicesListBox ?: return
        targetBox.removeAllViews()

        val inbox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        targetBox.addView(inbox)
        inboxBox = inbox
        lastInboxSignature = ""
        refreshInboxBox(force = true)

        // 首页第一张大卡：全家实时总地图（查看家庭所有手机位置）
        val mapCard = card(targetBox)
        titleText(mapCard, "全家实时位置总地图")
        bodyText(mapCard, "像手机自带「查找手机」一样，一张地图上同时看全家人所有手机的位置、电量和更新时间，可单独追踪某一台。", 13f)
        btn(btnRow(mapCard), "打开全家位置地图（当前已知 " + (store.liveInfo.size + 1) + " 台）", AppleStyle.BtnStyle.PRIMARY, fullWidth = true) {
            try {
                com.neubofy.veto.family.ui.FamilyMapActivity.start(this@FamilyActivity)
            } catch (e: Exception) {
                toast("打开地图失败：" + (e.message ?: e.javaClass.simpleName))
            }
        }
        val selfId = store.myMemberId()
        groupHeader(targetBox, "成员设备（${store.activeMembers().size} 台）")
        infoCard(targetBox, selfId, store.deviceName(), true)

        store.activeMembers().values.filter { it.memberId != selfId }.forEach { rec ->
            infoCard(targetBox, rec.memberId, rec.deviceName, false)
        }

        val hint = card(targetBox)
        titleText(hint, "互助使用说明", 16f)
        bodyText(hint, "点「挂失锁机」下发签名锁机指令（120 秒 TTL，需目标在线可达局域网或已配置公网中继）。非设备所有者（非 DO）不能禁止 Home/最近任务，仅系统锁屏与锁机页兜底。解锁须本机恢复密码家人审批或家人远程签名解锁。", 12.5f)
        val btnPair = btnRow(hint)
        btn(btnPair, "去家庭邀请/添加IP", AppleStyle.BtnStyle.TINTED_BLUE) { switchTab(1) }
        btn(btnPair, "跳转权限与DO自检", AppleStyle.BtnStyle.TINTED_BLUE) {
            startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_FRAGMENT, "PERMISSIONS"))
        }
    }

    private fun infoCard(parent: LinearLayout, memberId: String, name: String, isSelf: Boolean): LinearLayout {
        val p = card(parent)
        if (isSelf) p.background = AppleStyle.roundRect(this, AppleStyle.CARD_BG, 16f, AppleStyle.BLUE, 1)
        val now = System.currentTimeMillis()
        val live = store.liveInfo[memberId]
        val online = isSelf || (live != null && PresencePolicy.isOnline(now, live.lastSeenMs))
        val lockStr = if (isSelf) (if (store.isLocked) "已锁机·静默追踪中" else "未锁机") else (if (live?.locked == true) "已锁机" else "正常")

        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        p.addView(headRow)
        headRow.addView(View(this).apply {
            background = AppleStyle.circleDrawable(this@FamilyActivity, if (online) AppleStyle.GREEN else Color.parseColor("#C7C7CC"))
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { rightMargin = dp(8) }
        })
        headRow.addView(TextView(this).apply {
            text = if (isSelf) "$name（本机）" else name
            textSize = 17f
            setTextColor(AppleStyle.LABEL)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val lockedNow = if (isSelf) store.isLocked else (live?.locked == true)
        headRow.addView(AppleStyle.makeBadge(
            this,
            if (lockedNow) "已锁机" else if (online) "在线" else "离线",
            if (lockedNow) AppleStyle.TINT_RED_BG else if (online) AppleStyle.TINT_GREEN_BG else AppleStyle.CONTROL_GRAY,
            if (lockedNow) AppleStyle.RED_TEXT else if (online) AppleStyle.GREEN_TEXT else AppleStyle.LABEL_SECONDARY
        ))

        val lat = live?.lat ?: if (isSelf) cachedSelfCoord("lat") else null
        val lon = live?.lon ?: if (isSelf) cachedSelfCoord("lon") else null
        val lastSeenStr = if (isSelf) "本机在线" else "最后心跳：${fmtTime(live?.lastSeenMs ?: 0L)}"
        val batt = live?.battery ?: com.neubofy.veto.utils.Utils.getBatteryLevel(this)
        val hasCoord = lat != null && lon != null && !lat.isNaN() && !lon.isNaN() && lat != 0.0
        val locText = if (hasCoord && lat != null && lon != null) "坐标：%.5f, %.5f".format(lat, lon) else "坐标：暂无最新上报（可点定位刷新）"
        val pubIp = (live?.publicIp ?: store.getSetting("last_public_ip", "")).ifBlank { "暂无" }
        infoBox(p, "$lastSeenStr  ·  电量 $batt%  ·  $lockStr\n$locText\n公网 IP：$pubIp", 13f, AppleStyle.LABEL)

        if (hasCoord && lat != null && lon != null) {
            val r0 = btnRow(p)
            btn(r0, "查看位置地图", AppleStyle.BtnStyle.TINTED_BLUE) {
                showLocationMapDialog(lat, lon, live?.accuracy, name, live?.lastSeenMs ?: 0L)
            }
            btn(r0, "复制坐标", AppleStyle.BtnStyle.NEUTRAL) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("坐标", "$lat,$lon"))
                toast("已复制坐标 $lat,$lon")
            }
        }

        caption(p, "锁机与警报")
        val r1 = btnRow(p)
        btn(r1, "挂失锁机", AppleStyle.BtnStyle.DANGER) {
            if (isSelf) {
                val (_, _, passTs) = store.passMeta()
                if (passTs == 0L) {
                    promptSetPasscode("本机锁机前请先设置家庭口令（用于解锁）") { pNew ->
                        store.changePasscodeLocal(pNew)
                        sendLocalAction("lock")
                    }
                } else {
                    val d = AppleStyle.appleDialogBuilder(this).setTitle("本机测试锁机")
                        .setMessage("将锁死本机进入静默追踪。确认使用本机家庭口令解锁？")
                        .setPositiveButton("锁机") { _, _ -> sendLocalAction("lock") }
                        .setNegativeButton("取消", null).create()
                    d.show()
                    AppleStyle.styleDialog(d, AppleStyle.RED)
                }
            } else {
                runIo {
                    val sent = engine.sendSignedEnvelopeTo(memberId, "lock", emptyMap(), 120L)
                    if (sent) "锁机指令已进入送达通道（120 秒有效 TTL），目标在线收到后执行（不代表已完成）"
                    else "锁机未即时直达：目标当前不可 LAN 直连且中继未就绪；已放入局域网接力队列（120 秒内有效，断网不可即时锁机）"
                }
            }
        }
        btn(r1, "解锁", AppleStyle.BtnStyle.SUCCESS) { if (isSelf) promptSelfUnlockGuide() else sendPeerOrSelf(memberId, false, "unlock") }
        btn(r1, "警报开", AppleStyle.BtnStyle.WARNING) { sendPeerOrSelf(memberId, isSelf, "alarm_on") }
        btn(r1, "警报停", AppleStyle.BtnStyle.NEUTRAL) { sendPeerOrSelf(memberId, isSelf, "alarm_off") }

        caption(p, "现场取证")
        val r2 = btnRow(p)
        btn(r2, "前后双摄", AppleStyle.BtnStyle.TINTED_BLUE) { sendPeerOrSelf(memberId, isSelf, "photo") }
        btn(r2, "录音30s", AppleStyle.BtnStyle.TINTED_BLUE) { sendPeerOrSelf(memberId, isSelf, "audio", mapOf("secs" to "30")) }
        btn(r2, "定位", AppleStyle.BtnStyle.TINTED_BLUE) { sendPeerOrSelf(memberId, isSelf, "locate") }

        caption(p, "防盗模式与高危")
        val r3 = btnRow(p)
        btn(r3, "防盗模式开", AppleStyle.BtnStyle.TINTED_ORANGE) { sendPeerOrSelf(memberId, isSelf, "arm_theft") }
        btn(r3, "防盗模式关", AppleStyle.BtnStyle.NEUTRAL) { sendPeerOrSelf(memberId, isSelf, "disarm_theft") }
        btn(r3, "抹除", AppleStyle.BtnStyle.TINTED_RED) { promptWipe(memberId, name, isSelf) }
        return p
    }

    private fun refreshInboxBox(force: Boolean) {
        val box = inboxBox ?: return
        val items = runCatching { com.neubofy.veto.family.recovery.RecoveryManager.get(this).inboxItems() }.getOrDefault(emptyList())
        val sig = items.joinToString("|") { it.requestId + ":" + it.expiresAtMs + ":" + it.requesterName }
        if (!force && sig == lastInboxSignature) return
        lastInboxSignature = sig
        box.removeAllViews()
        if (items.isEmpty()) {
            box.visibility = View.GONE
            return
        }
        box.visibility = View.VISIBLE
        val cardBox = card(box)
        titleText(cardBox, "家人解锁审批（${items.size}）")
        bodyText(cardBox, "其他家人提交的专用恢复密码解锁申请。请电话核实本人后再批准；本机批准将用你的签名发送解锁指令。", 12.5f)
        val now = System.currentTimeMillis()
        for (item in items) {
            val mins = ((item.expiresAtMs - now).coerceAtLeast(1L) + 59_999L) / 60_000L
            val tail = item.requestId.takeLast(6)
            val who = item.requesterName.ifBlank { item.requesterId.take(8) }
            infoBox(cardBox, "$who 申请解锁 · 单号尾号 $tail\n剩余有效期约 $mins 分钟", 12.5f)
            val row = btnRow(cardBox)
            btn(row, "批准解锁", AppleStyle.BtnStyle.SUCCESS) { decideInboxInbox(item.requestId, true) }
            btn(row, "拒绝", AppleStyle.BtnStyle.NEUTRAL) { decideInboxInbox(item.requestId, false) }
            wSpace(cardBox)
        }
    }

    private fun decideInboxInbox(requestId: String, approve: Boolean) {
        scope.launch {
            val msg = withContext(Dispatchers.IO) {
                runCatching { com.neubofy.veto.family.recovery.RecoveryManager.get(this@FamilyActivity).approveInbox(requestId, approve) }
                    .getOrElse { "审批发送异常：" + (it.message ?: "未知错误") }
            }
            toast(if (msg.isEmpty()) (if (approve) "已发出签名批准，对方在线收到后解锁" else "已发出拒绝意见") else msg)
            refreshInboxBox(force = true)
        }
    }

    private fun promptRecoveryPasswordSetup() {
        val rm = com.neubofy.veto.family.recovery.RecoveryManager.get(this)
        val hasOld = rm.hasRecoveryPassword()
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val oldIn: EditText? = if (hasOld) input(wrap, "原恢复密码", password = true) else {
            bodyText(wrap, "首次设置（8～64 位），仅保存在本机，永不同步", 12.5f)
            null
        }
        val newIn = input(wrap, "新恢复密码（8～64 位）", password = true)
        val confirmIn = input(wrap, "再次输入新密码确认", password = true)
        val d = AppleStyle.appleDialogBuilder(this)
            .setTitle(if (hasOld) "修改本机专用恢复密码" else "设置本机专用恢复密码")
            .setMessage("仅保存在本机、永不同步；锁机后输入它只会提交申请，需另一家庭成员批准才解锁。")
            .setView(wrap)
            .setPositiveButton("保存") { _, _ ->
                val oldP = oldIn?.text?.toString()
                val newP = newIn.text.toString()
                val cfP = confirmIn.text.toString()
                if (newP != cfP) { toast("两次输入的新恢复密码不一致"); return@setPositiveButton }
                if (newP.length !in 8..64) { toast("恢复密码长度须为 8～64 位"); return@setPositiveButton }
                // 120k PBKDF2 放工作线程，避免阻塞主线程
                Thread {
                    val err = rm.setRecoveryPassword(oldP, newP)
                    runOnUiThread {
                        toast(if (err.isEmpty()) "恢复密码已保存（仅存本机，不会同步）" else err)
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .create()
        d.show()
        AppleStyle.styleDialog(d, AppleStyle.BLUE)
    }

    private fun cachedSelfCoord(key: String): Double? {
        return try {
            val json = EvidenceHub.get(this).lastCachedLocationJson(this) ?: return null
            val v = JSONObject(json).optDouble(key, Double.NaN)
            if (v.isNaN()) null else v
        } catch (_: Exception) { null }
    }

    private fun sendLocalAction(action: String, params: Map<String, String> = emptyMap()) {
        // 本机直解硬编码拒绝：即使其他入口误调 sendLocalAction("unlock") 也绝不执行解锁
        if (action == "unlock") {
            toast("本机锁机不能直接自解，请在锁机页输入恢复密码提交审批或由家人远程解锁")
            return
        }
        scope.launch {
            toast("正在执行 $action ...")
            val s = withContext(Dispatchers.IO) { engine.runAction(action, params, "local_" + System.currentTimeMillis()) }
            toast(s)
        }
    }

    private fun sendPeerOrSelf(memberId: String, isSelf: Boolean, action: String, params: Map<String, String> = emptyMap()) {
        if (isSelf) {
            sendLocalAction(action, params)
            return
        }
        if (action == "unlock") {
            runIo {
                val sent = engine.sendSignedEnvelopeTo(memberId, "unlock", emptyMap(), 120L)
                if (sent) "已发出签名解锁指令（120 秒有效），目标在线收到后解锁，不代表已执行"
                else "解锁指令未进入直连或中继即时通道（目标离线或中继未配置）；已保留局域网接力队列（120 秒有效）"
            }
            return
        }
        runIo {
            val (ok, taskId) = engine.sendCommand(memberId, action, params)
            if (ok) "指令 $action 已进入送达通道 ($taskId)，结果将广播全家"
            else "目标暂未即时可达，指令已入局域网接力队列（联网同步后投递，过期作废）：$taskId"
        }
    }

    private fun promptSelfUnlockGuide() {
        val d = AppleStyle.appleDialogBuilder(this)
            .setTitle("本机不能自行解锁")
            .setMessage("为防止小偷获取本机后自解，本机锁机态不支持界面直接解锁。\n\n可选方式：\n1) 在锁机页输入本机专用恢复密码，向家人提交解锁申请（10 分钟内有效），由任一其他白名单家人批准；\n2) 请家人在其手机成员卡点击「解锁」远程签名解锁。")
            .setPositiveButton("知道了", null)
            .create()
        d.show()
        AppleStyle.styleDialog(d, AppleStyle.BLUE)
    }

    private fun promptWipe(memberId: String, targetName: String, isSelf: Boolean) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            setBackgroundColor(AppleStyle.CARD_BG)
        }
        val et = input(container, "请输入完整设备名称：$targetName")
        val d = AppleStyle.appleDialogBuilder(this)
            .setTitle("不可逆远程抹除确认")
            .setMessage("将对「$targetName」执行恢复出厂抹除（含外部存储），执行前会连发最后定位给全家。输入目标完整设备名以确认：")
            .setView(container)
            .setPositiveButton("确认抹除") { _, _ ->
                val typed = et.text.toString().trim()
                if (typed != targetName) { toast("设备名称不匹配，已取消抹除"); return@setPositiveButton }
                runIo {
                    val (ok, _) = engine.sendCommand(memberId, "wipe", mapOf("confirmName" to typed), ttlSec = 120L)
                    if (ok) "抹除指令已送达目标执行" else "目标离线：抹除令已带 2 分钟时效排队投递（过期自动作废防误抹）"
                }
            }
            .setNegativeButton("取消", null)
            .create()
        d.show()
        AppleStyle.styleDialog(d, AppleStyle.RED)
    }

    // ---------------- Tab 1: Family & Invite ----------------
    private fun buildFamilyPanel() {
        familyBox.removeAllViews()

        // 顶部最显眼扫一扫入口（开源 ZXing 原生扫码界面，带手电筒/自动对焦）
        // 家人组队房间卡：像面对面建群，口令 + 蓝牙 + 唯一编号自动互核
        val rm = card(familyBox)
        titleText(rm, "建家庭 / 进家庭房间（爸妈爷奶一起进，推荐）")
        bodyText(rm, "发起人点「建家庭房间」选个口令；其他人只要在同一个网络、蓝牙打开并配对成功，点「进家庭房间」输入同一个口令，就会自动核对口令、蓝牙和唯一设备编号，全对上直接进同一个家庭。", 13f)
        bodyText(rm, "先点一下这台是谁（设好后地图和成员列表直接显示称谓）：", 13f)
        val rolesRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val rolesRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun roleChip(label: String, parentRow: LinearLayout) {
            val tv = TextView(this).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(AppleStyle.LABEL)
                setPadding(0, dp(10), 0, dp(10))
                background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.BG_GROUPED, 18f)
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(4), dp(4), dp(4), dp(4))
            tv.setOnClickListener {
                store.setDeviceName(label)
                toast("本机称谓已设为「$label」，总地图和列表都会显示这个名字")
            }
            parentRow.addView(tv, lp)
        }
        for (r in listOf("爸爸", "妈妈", "爷爷", "奶奶")) roleChip(r, rolesRow1)
        for (r in listOf("哥哥", "姐姐", "弟弟", "妹妹")) roleChip(r, rolesRow2)
        rm.addView(rolesRow1)
        rm.addView(rolesRow2)

        btn(btnRow(rm), "① 建家庭房间（我是发起人，选口令）", AppleStyle.BtnStyle.PRIMARY, fullWidth = true) {
            val etBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
            val passEt = input(etBox, "房间口令（4-16位字母或数字，告诉家人）", (1000..9999).random().toString())
            val d = AppleStyle.appleDialogBuilder(this).setTitle("创建家庭房间").setView(etBox)
                .setPositiveButton("开启房间") { _, _ ->
                    val passVal = passEt.text.toString().trim()
                    if (passVal.length < 4) { toast("房间口令至少 4 位"); return@setPositiveButton }
                    try {
                        if (!store.isInFamily()) {
                            store.createFamily("我们的家庭", passVal)
                            engine.start()
                        }
                        val r = com.neubofy.veto.family.pair.FaceToFaceManager.openRoomWindow(this, passVal)
                        val codeNow = com.neubofy.veto.family.pair.FaceToFaceManager.myShortCode(this)
                        AppleStyle.appleDialogBuilder(this).setTitle("房间已开启")
                            .setMessage("本房间口令：$passVal\n本机唯一编号：$codeNow\n\n让家人在「家庭邀请 → ② 进家庭房间」输入口令 $passVal 即可自动核对蓝牙和编号加入（5 分钟内有效）。")
                            .setPositiveButton("好的", null).create().also { it.show(); AppleStyle.styleDialog(it) }
                    } catch (e: Exception) {
                        toast("开启房间失败：" + (e.message ?: ""))
                    }
                }.setNegativeButton("取消", null).create()
            d.show()
            AppleStyle.styleDialog(d)
        }
        btn(btnRow(rm), "② 进家庭房间（输入房间口令加入）", AppleStyle.BtnStyle.SUCCESS, fullWidth = true) {
            val etBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
            val passEt = input(etBox, "输入发起人告诉你的房间口令（如 8866）")
            val d = AppleStyle.appleDialogBuilder(this).setTitle("进入家庭房间").setView(etBox)
                .setPositiveButton("自动核对并加入") { _, _ ->
                    val passVal = passEt.text.toString().trim()
                    if (passVal.length < 4) { toast("请输入房间口令（至少4位）"); return@setPositiveButton }
                    runIo {
                        com.neubofy.veto.family.pair.FaceToFaceManager.start(this@FamilyActivity, passVal, "")
                    }
                }.setNegativeButton("取消", null).create()
            d.show()
            AppleStyle.styleDialog(d)
        }

        val sc = card(familyBox)
        titleText(sc, "扫一扫二维码加入家庭")
        bodyText(sc, "对准对方手机「家庭邀请」里的二维码，自动识别，不用再手抄长邀请码。", 13f)
        btn(btnRow(sc), "打开扫一扫", AppleStyle.BtnStyle.SUCCESS, fullWidth = true) {
            qrScanLauncher.launch(Intent(this@FamilyActivity, QrScanActivity::class.java))
        }

        // Face-to-face triple-verified pairing (主推：像微信面对面建群，不用扫码)
        val f2f = card(familyBox)
        titleText(f2f, "面对面建家庭（像微信面对面建群，不用扫码）")
        bodyText(f2f, "两台手机凑在一起：蓝牙打开、输入同一个口令、把对方的「设备编号」粘贴过来，三重核对全对就自动连上。", 13f)
        val myCode = try { com.neubofy.veto.family.pair.FaceToFaceManager.myShortCode(this) } catch (_: Exception) { "" }
        val codeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        f2f.addView(codeRow)
        codeRow.addView(TextView(this).apply {
            text = "本机编号：$myCode"
            textSize = 20f
            setTextColor(Color.parseColor("#007AFF"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
        })
        btn(codeRow, "复制本机编号", AppleStyle.BtnStyle.TINTED_BLUE) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val codeToCopy = try { com.neubofy.veto.family.pair.FaceToFaceManager.myShortCode(this) } catch (_: Exception) { myCode }
                cm.setPrimaryClip(ClipData.newPlainText("device_code", codeToCopy))
                toast("本机编号已复制，到对方手机点「粘贴」即可")
            } catch (e: Exception) {
                toast("复制失败：" + (e.message ?: ""))
            }
        }
        val passEt = input(f2f, "面对面口令（两台输同一个，如 8866）")
        passEt.inputType = InputType.TYPE_CLASS_TEXT
        passEt.filters = arrayOf(android.text.InputFilter.LengthFilter(16))
        val peerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        f2f.addView(peerRow)
        val peerEt = input(peerRow, "粘贴对方编号，如 ABCD-EFGH")
        peerEt.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        peerEt.filters = arrayOf(android.text.InputFilter.AllCaps(), android.text.InputFilter.LengthFilter(32))
        peerEt.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(6); topMargin = dp(4); bottomMargin = dp(8)
        }
        btn(peerRow, "粘贴", AppleStyle.BtnStyle.TINTED_BLUE) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val raw = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
                val cleaned = raw?.filter { !it.isWhitespace() }?.uppercase(Locale.US).orEmpty()
                if (cleaned.isBlank()) {
                    toast("剪贴板是空的，请先到对方手机点复制本机编号")
                } else {
                    peerEt.setText(cleaned)
                    peerEt.setSelection(peerEt.text.length)
                    toast("已从剪贴板粘贴")
                }
            } catch (_: Exception) {
                toast("剪贴板是空的，请先到对方手机点复制本机编号")
            }
        }
        btn(btnRow(f2f), "开始面对面连接（核验三要素）", AppleStyle.BtnStyle.PRIMARY, fullWidth = true) {
            val passVal = passEt.text.toString().trim()
            val codeVal = peerEt.text.toString().trim().uppercase(Locale.US)
            runIo {
                com.neubofy.veto.family.pair.FaceToFaceManager.start(this@FamilyActivity, passVal, codeVal)
            }
        }
        btn(btnRow(f2f), "打开系统蓝牙设置配对", AppleStyle.BtnStyle.NEUTRAL) {
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (e: Exception) {
                toast("无法打开蓝牙设置：" + (e.message ?: ""))
            }
        }

        // Nearby phones on same Wi-Fi: 1-tap pairing without QR or typing
        val cn = card(familyBox)
        titleText(cn, "附近同网络手机（一键连接）")
        bodyText(cn, "只要对方也开着这个 App 并连着同一个 Wi-Fi，这里会自动出现对方的手机。点一下「一键连接」，对方在手机上点「同意」就连上了，不用扫码也不用打字。", 13f)
        btn(btnRow(cn), "刷新附近手机", AppleStyle.BtnStyle.TINTED_BLUE, fullWidth = true) {
            refreshNearbyDevices(true)
        }
        val nb = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        cn.addView(nb)
        nearbyBox = nb
        refreshNearbyDevices(false)

        val c1 = card(familyBox)
        titleText(c1, if (store.isInFamily()) "当前家庭：${store.familyName()}" else "尚未加入家庭")
        bodyText(c1, if (store.isInFamily()) "家庭平级守护已开启，所有在册成员权限完全平等。" else "可独立使用，也可创建或加入家庭与家人互助。")
        infoBox(c1, "我的设备 ID：${store.myMemberId()}\n公钥指纹：${store.pubKey().take(18)}...\n平级规则：所有成员权限完全平等；任何成员都不能被远程从本机白名单里删除。", 12.5f)

        val nameEt = input(c1, "修改本机显示名称（如：A-红米K80）", store.deviceName())
        btn(btnRow(c1), "保存本机名称", AppleStyle.BtnStyle.PRIMARY, fullWidth = true) {
            store.setDeviceName(nameEt.text.toString().ifBlank { store.deviceName() })
            toast("名称已保存，心跳同步后家人可见")
            buildFamilyPanel()
        }
        val cr = btnRow(c1)
        btn(cr, "创建家庭", AppleStyle.BtnStyle.SUCCESS) { promptCreateFamily() }
        btn(cr, "修改家庭口令", AppleStyle.BtnStyle.TINTED_BLUE) {
            promptSetPasscode("修改家庭口令（全家同步生效）") { newPass ->
                store.changePasscodeLocal(newPass)
                val meta = store.passMeta()
                store.activeMembers().keys.filter { it != store.myMemberId() }.forEach { m ->
                    engine.sendCommand(m, "set_pass_hash", mapOf("salt" to meta.first, "hash" to meta.second, "ts" to meta.third.toString()))
                }
                toast("家庭口令已更新并同步到在线成员")
            }
        }

        val c2 = card(familyBox)
        titleText(c2, "邀请其他手机加入（10分钟有效）")
        bodyText(c2, "两部手机连同一个 Wi-Fi，或都装 Tailscale 登同一网络时最方便。生成二维码后让对方扫码（或复制邀请码粘贴加入）。", 13f)
        btn(btnRow(c2), "生成二维码/邀请码", AppleStyle.BtnStyle.PRIMARY, fullWidth = true) { showInviteDialog() }
        val ir2 = btnRow(c2)
        btn(ir2, "扫码邀请二维码", AppleStyle.BtnStyle.SUCCESS) { qrScanLauncher.launch(Intent(this, QrScanActivity::class.java)) }
        btn(ir2, "粘贴邀请码加入", AppleStyle.BtnStyle.TINTED_BLUE) { promptJoinFamily() }

        if (store.isInFamily()) {
            val c3 = card(familyBox)
            titleText(c3, "家庭成员白名单（${store.activeMembers().size} 台在册）")
            store.whitelist().values.sortedBy { it.deviceName }.forEach { rec ->
                val item = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.BG_GROUPED, 12f)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(4); bottomMargin = dp(8)
                    }
                }
                c3.addView(item)
                val statusLabel = when {
                    rec.memberId == store.myMemberId() -> "本机 · 在册"
                    rec.removed -> "已移除"
                    else -> "在册成员"
                }
                item.addView(TextView(this).apply {
                    text = "${rec.deviceName}  ·  $statusLabel"
                    textSize = 15f
                    setTextColor(if (rec.removed) AppleStyle.LABEL_SECONDARY else AppleStyle.LABEL)
                    typeface = AppleStyle.MEDIUM_TYPEFACE
                })
                item.addView(TextView(this).apply {
                    text = "ID: ${rec.memberId.take(14)}"
                    textSize = 12f
                    setTextColor(AppleStyle.LABEL_TERTIARY)
                    typeface = Typeface.MONOSPACE
                    setPadding(0, dp(2), 0, 0)
                })
                if (rec.memberId != store.myMemberId() && !rec.removed) {
                    val rr = btnRow(item)
                    btn(rr, "移出家庭", AppleStyle.BtnStyle.TINTED_RED) {
                        val d = AppleStyle.appleDialogBuilder(this).setTitle("移出成员")
                            .setMessage("将「${rec.deviceName}」的公钥从家庭白名单移除（如它已丢失，此举可阻止它再控制家人手机）。")
                            .setPositiveButton("移除") { _, _ ->
                                store.removeMember(rec.memberId)
                                engine.scope.launch { engine.runSyncRound() }
                                buildFamilyPanel()
                            }.setNegativeButton("取消", null).create()
                        d.show()
                        AppleStyle.styleDialog(d, AppleStyle.RED)
                    }
                }
            }
            btn(btnRow(c3), "本机本地退出家庭", AppleStyle.BtnStyle.NEUTRAL, fullWidth = true) {
                promptFamilyPasscodeInput("输入家庭口令退出家庭（本机操作）") { ok ->
                    if (ok) { store.leaveFamilyLocal(); buildFamilyPanel(); toast("已退出家庭") }
                }
            }
        }
    }

    private fun refreshNearbyDevices(notifyToast: Boolean = false) {
        val box = nearbyBox ?: return
        val list: List<NearbyDevice> = try { engine.nearbyDevices() } catch (_: Exception) { emptyList() }
        box.removeAllViews()
        if (list.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "正在搜索同一 Wi-Fi 下的手机…（请确认对方 App 已打开或后台运行）"
                textSize = 12.5f
                setTextColor(AppleStyle.LABEL_TERTIARY)
                setLineSpacing(dp(2).toFloat(), 1.15f)
                setPadding(dp(4), dp(8), dp(4), dp(10))
            })
        } else {
            for (nearby in list) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = AppleStyle.roundRect(this@FamilyActivity, Color.parseColor("#F2F2F7"), 12f)
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(4); bottomMargin = dp(8)
                    }
                }
                box.addView(row)
                val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                info.addView(TextView(this).apply {
                    text = nearby.deviceName.ifBlank { "未命名手机" }
                    textSize = 15f
                    setTextColor(Color.parseColor("#1C1C1E"))
                    setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                })
                info.addView(TextView(this).apply {
                    if (nearby.sameFamily) {
                        text = "已在同一家庭 · 自动直连"
                        setTextColor(AppleStyle.GREEN_TEXT)
                    } else {
                        val ipShort = nearby.url.removePrefix("http://").removePrefix("https://").substringBefore(":")
                        text = "未加入家庭" + (if (ipShort.isNotBlank()) " · IP $ipShort" else "")
                        setTextColor(AppleStyle.ORANGE_TEXT)
                    }
                    textSize = 12f
                    setPadding(0, dp(3), 0, 0)
                })
                if (nearby.sameFamily) {
                    row.addView(AppleStyle.makeBadge(this, "已连通", AppleStyle.TINT_GREEN_BG, AppleStyle.GREEN_TEXT).apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) }
                    })
                } else {
                    lateinit var connectBtn: Button
                    connectBtn = btn(row, if (nearPairBusy) "等待对方确认…" else "一键连接", AppleStyle.BtnStyle.PRIMARY) {
                        if (nearPairBusy) return@btn
                        nearPairBusy = true
                        connectBtn.isEnabled = false
                        connectBtn.text = "等待对方确认…"
                        connectBtn.alpha = 0.6f
                        runIo {
                            val res = try {
                                engine.startNearPair(nearby.url)
                            } catch (e: Exception) {
                                "连接失败：" + (e.message ?: e.javaClass.simpleName)
                            } finally {
                                nearPairBusy = false
                            }
                            uiHandler.post { if (!isFinishing) refreshNearbyDevices(false) }
                            res
                        }
                    }
                    connectBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) }
                    connectBtn.textSize = 13f
                    connectBtn.minWidth = 0
                    connectBtn.minimumWidth = 0
                    if (nearPairBusy) { connectBtn.isEnabled = false; connectBtn.alpha = 0.6f }
                }
            }
        }
        if (notifyToast) {
            toast(if (list.isEmpty()) "发现了 0 台附近手机，请确认对方 App 已打开并连着同一 Wi-Fi" else "发现了 ${list.size} 台附近手机")
        }
    }

    private fun promptCreateFamily() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            setBackgroundColor(AppleStyle.CARD_BG)
        }
        val nameEt = input(container, "家庭名称", "我的家庭")
        val passEt = input(container, "家庭统一口令（解锁锁机用，建议8位以上）")
        val d = AppleStyle.appleDialogBuilder(this).setTitle("创建家庭")
            .setView(container)
            .setPositiveButton("创建") { _, _ ->
                val pass = passEt.text.toString()
                if (pass.length < 4) { toast("家庭口令至少4位（建议8位以上）"); return@setPositiveButton }
                store.createFamily(nameEt.text.toString().ifBlank { "我的家庭" }, pass)
                engine.start()
                toast("家庭创建成功！可点「生成二维码/邀请码」邀请家人加入")
                buildFamilyPanel()
            }.setNegativeButton("取消", null).create()
        d.show()
        AppleStyle.styleDialog(d)
    }

    private fun showInviteDialog() {
        // 简化连接体验：未建家庭时点生成邀请，若已设口令直接一键建家出码；未设口令则随机预填6位口令一步建家，不再把用户卡在提示上
        if (!store.isInFamily()) {
            if (store.passMeta().third > 0L) {
                store.createFamilyKeepPasscode("我的家庭")
                engine.start()
            } else {
                val randPass = (100000..999999).random().toString()
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0); setBackgroundColor(AppleStyle.CARD_BG) }
                val et = input(box, "本机家庭口令（至少4位，可自改）", randPass)
                val d = AppleStyle.appleDialogBuilder(this).setTitle("一键建家并生成邀请")
                    .setMessage("当前还没建家庭，已为你预填一个口令。点确定自动创建家庭并生成邀请码：")
                    .setView(box)
                    .setPositiveButton("建家并生成") { _, _ ->
                        val p = et.text.toString().trim()
                        if (p.length < 4) { toast("口令至少4位"); return@setPositiveButton }
                        store.createFamily("我的家庭", p)
                        engine.start()
                        showInviteDialog()
                    }.setNegativeButton("取消", null).create()
                d.show()
                AppleStyle.styleDialog(d)
                return
            }
        }
        val inv = try { engine.issueInvite() } catch (e: Exception) { toast(e.message ?: "生成失败"); return }
        val code = inv.toCompactCode()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(AppleStyle.CARD_BG)
            setPadding(dp(16), dp(8), dp(16), dp(10))
        }
        try {
            val qrBmp = makeQrBitmap(inv.toJson().toString(), 560)
            val qrFrame = FrameLayout(this).apply {
                background = AppleStyle.roundRect(this@FamilyActivity, Color.WHITE, 14f, AppleStyle.SEPARATOR, 1)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                val lp = LinearLayout.LayoutParams(dp(230), dp(230))
                lp.topMargin = dp(4)
                layoutParams = lp
            }
            qrFrame.addView(ImageView(this).apply {
                setImageBitmap(qrBmp)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            })
            container.addView(qrFrame)
        } catch (_: Exception) {}
        bodyText(container, "请家人在「设备互助 / 家庭邀请」里点「扫码邀请二维码」扫码", 13f).gravity = Gravity.CENTER_HORIZONTAL
        store.putSetting("last_invite_code", code)
        try {
            val cm0 = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm0.setPrimaryClip(ClipData.newPlainText("invite", code))
        } catch (_: Exception) {}
        val codeTv = TextView(this).apply {
            text = code
            textSize = 12.5f
            setTextColor(AppleStyle.LABEL)
            background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.BG_GROUPED, 10f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        }
        container.addView(codeTv)
        val scroll = ScrollView(this).apply { setBackgroundColor(AppleStyle.CARD_BG); addView(container) }
        val d = AppleStyle.appleDialogBuilder(this).setTitle("家庭邀请（10分钟有效）").setView(scroll)
            .setPositiveButton("复制邀请码") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("invite", code))
                toast("邀请码已复制，发给家人粘贴加入即可")
            }
            .setNeutralButton("显示IP供手填") { _, _ ->
                val ips = engine.ownUrls()
                val d2 = AppleStyle.appleDialogBuilder(this).setTitle("邀请人可连地址")
                    .setMessage(ips.joinToString("\n") + "\n\n如果都连了同一 Wi-Fi，直接输入 IP:端口（如 ${ips.firstOrNull()?.removePrefix("http://") ?: "192.168.1.5:18765"}）也能加入。")
                    .setPositiveButton("好", null).create()
                d2.show()
                AppleStyle.styleDialog(d2)
            }
            .setNegativeButton("关闭", null).create()
        d.show()
        AppleStyle.styleDialog(d)
    }

    private fun promptJoinFamily(prefillCode: String = "", prefillIp: String = "") {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            setBackgroundColor(AppleStyle.CARD_BG)
        }
        val codeEt = input(container, "粘贴邀请码或 JSON 邀请", prefillCode)
        codeEt.minLines = 2
        val ipEt = input(container, "邀请人 IP:端口（可选，同Wi-Fi连不上自动填时备查，如192.168.1.5:18765）", prefillIp)
        val d = AppleStyle.appleDialogBuilder(this).setTitle("加入家庭")
            .setView(container)
            .setPositiveButton("确认加入") { _, _ ->
                val code = codeEt.text.toString().trim()
                val ip = ipEt.text.toString().trim()
                if (code.isEmpty()) { toast("请填写邀请码"); return@setPositiveButton }
                runIo {
                    val r = engine.joinFamily(code, if (ip.isNotBlank()) ip else null)
                    uiHandler.postDelayed({ if (!isFinishing) { rebuildWizard(); rebuildCurrentTab() } }, 3000L)
                    r
                }
            }
            .setNegativeButton("取消", null).create()
        d.show()
        AppleStyle.styleDialog(d)
    }

    private fun promptSetPasscode(title: String, onOk: (String) -> Unit) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            setBackgroundColor(AppleStyle.CARD_BG)
        }
        val et = input(container, "新的家庭口令")
        et.inputType = InputType.TYPE_CLASS_TEXT
        val d = AppleStyle.appleDialogBuilder(this).setTitle(title).setView(container)
            .setPositiveButton("确定") { _, _ -> onOk(et.text.toString().trim()) }
            .setNegativeButton("取消", null).create()
        d.show()
        AppleStyle.styleDialog(d)
    }

    private fun promptFamilyPasscodeInput(title: String, cb: (Boolean) -> Unit) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            setBackgroundColor(AppleStyle.CARD_BG)
        }
        val et = input(container, "家庭口令", password = true)
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val d = AppleStyle.appleDialogBuilder(this).setTitle(title).setView(container)
            .setPositiveButton("确认") { _, _ ->
                val r = store.verifyPasscodeLocal(et.text.toString())
                if (r is PasscodeGate.Result.Success) cb(true)
                else { cb(false); toast(if (r is PasscodeGate.Result.Frozen) "口令冷却中，请 ${r.remainSeconds} 秒后再试" else "口令错误") }
            }.setNegativeButton("取消", null).create()
        d.show()
        AppleStyle.styleDialog(d)
    }

    // ---------------- Tab 2: Golden Hour checklist, Evidence & Audit ----------------
    private val checklistLabels = listOf(
        Pair("call_self_check_nearby", "① 拨打丢失手机电话 / 派人立即去最后停留点查看（先确认掉在哪）"),
        Pair("lock_protect_trace", "② 在「设备互助」按锁机（启动静默追踪取证 + 锁屏通报）"),
        Pair("police_110_imei", "③ 拨打 110 报警：照「报警口播稿」报 IMEI/型号/实时轨迹（安全优先，警方协查）"),
        Pair("freeze_pay_wechat_alipay", "④ 冻结微信/支付宝快捷支付与网银（不等 SIM 挂失）"),
        Pair("change_email_password", "⑤ 修改主邮箱密码"),
        Pair("change_wechat_bank_pwd", "⑥ 修改微信/网银等核心账户密码并踢掉陌生登录设备"),
        Pair("beware_fishing_sms", "⑦ 警惕「你手机找到了点链接查看」钓鱼短信（72小时高发）"),
        Pair("sim_freeze_last_step", "⑧ 最后一步再挂失 SIM 卡（切勿第一步挂失：会亲手掐断丢失机定位流量！）"),
        Pair("check_bank_bills", "⑨ 补卡后查银行卡/免密扣费账单与邮箱自动转发规则"),
        Pair("report_imei_police_station", "⑩ 向派出所补充 IMEI、串号、公网 IP 时间戳与照片证据包"),
        Pair("export_evidence_backup", "⑪ 导出并备份完整证据时间轴到家庭其他设备")
    )

    private fun buildFeedList() {
        feedBox.removeAllViews()
        lastFeedRefresh = System.currentTimeMillis()

        val c1 = card(feedBox)
        titleText(c1, "黄金一小时与后续补救（勾选状态全家同步）")
        val warnBox = TextView(this).apply {
            text = "顺序铁律：先锁机追踪取证报警、改密码冻结支付 → 最后才挂失 SIM。勾选后自动同步给所有在线家人，谁处理的、几点处理的全家可见。"
            textSize = 13f
            setTextColor(AppleStyle.RED_TEXT)
            setLineSpacing(dp(2).toFloat(), 1.15f)
            background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.TINT_RED_BG, 10f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2); bottomMargin = dp(6)
            }
        }
        c1.addView(warnBox)

        checklistLabels.forEachIndexed { idx, (key, label) ->
            val cb = AppleStyle.makeCheckBox(this, label, store.isChecklistDone(key))
            cb.setOnCheckedChangeListener { _, isChecked ->
                store.packChecklistChange(key, isChecked)
                scope.launch(Dispatchers.IO) { engine.runSyncRound() }
            }
            c1.addView(cb)
            if (idx != checklistLabels.lastIndex) c1.addView(AppleStyle.makeSeparator(this))
        }

        val c2 = card(feedBox)
        evidenceTitleTv = titleText(c2, "家庭取证收件箱（本机已收到 ${evidenceCount()} 份证据包）")
        bodyText(c2, "每份证据包都带原手机签名，家人之间可互备补拉；通知只发在家人手机上。点「查看详情」看双摄原图、听录音、看定位或解析基站/Wi-Fi 位置。", 13f)
        val eBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        evidenceItemsBox = eBox
        c2.addView(eBox)

        val c3 = card(feedBox)
        titleText(c3, "家庭审计动态（最近 60 条，全员签名可追溯）")
        val aBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        auditBox = aBox
        c3.addView(aBox)

        refreshEvidenceAndAudit()
    }

    private fun refreshEvidenceAndAudit() {
        evidenceTitleTv?.text = "家庭取证收件箱（本机已收到 ${evidenceCount()} 份证据包）"
        val eBox = evidenceItemsBox
        if (eBox != null) {
            eBox.removeAllViews()
            val list = EvidenceHub.get(this).repo.listManifests(25)
            if (list.isEmpty()) {
                infoBox(eBox, "暂无证据包。可在「设备互助」点本机「前后双摄」测试一下。", 13f, AppleStyle.LABEL_SECONDARY)
            }
            list.take(15).forEach { m ->
                val item = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.BG_GROUPED, 12f)
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(4); bottomMargin = dp(10)
                    }
                    setOnClickListener { showEvidenceDetail(m) }
                }
                eBox.addView(item)

                val titleRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                item.addView(titleRow)
                titleRow.addView(TextView(this).apply {
                    text = EvidenceHub.get(this@FamilyActivity).reasonLabel(m.reason)
                    textSize = 15f
                    setTextColor(AppleStyle.LABEL)
                    typeface = AppleStyle.MEDIUM_TYPEFACE
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                titleRow.addView(TextView(this).apply {
                    text = fmtTime(m.ts)
                    textSize = 11.5f
                    setTextColor(AppleStyle.LABEL_SECONDARY)
                    setPadding(dp(6), 0, 0, 0)
                })

                val hasCoord = m.lat != null && m.lon != null && !m.lat.isNaN() && !m.lon.isNaN() && m.lat != 0.0
                val coordStr = if (hasCoord && m.lat != null && m.lon != null) "坐标：%.5f, %.5f" .format(m.lat, m.lon) else "坐标：暂无 GPS（详情内可基站/Wi-Fi 解析）"
                item.addView(TextView(this).apply {
                    text = "${m.sourceDeviceName} · ${m.media.size} 个附件\n$coordStr"
                    textSize = 13f
                    setTextColor(AppleStyle.LABEL_SECONDARY)
                    setLineSpacing(dp(2).toFloat(), 1.12f)
                    setPadding(0, dp(6), 0, dp(6))
                })

                twoBtnRow(
                    item,
                    "查看详情", AppleStyle.BtnStyle.TINTED_BLUE, { showEvidenceDetail(m) },
                    "查看位置地图", AppleStyle.BtnStyle.TINTED_GREEN, {
                        if (hasCoord && m.lat != null && m.lon != null) {
                            showLocationMapDialog(m.lat, m.lon, m.accuracy, m.sourceDeviceName, m.ts)
                        } else {
                            toast("该证据暂无 GPS 坐标，可在详情里尝试基站+Wi-Fi 解析")
                        }
                    }
                )
            }
        }

        val aBox = auditBox
        if (aBox != null) {
            aBox.removeAllViews()
            val logs = store.recentAudit(60).asReversed()
            if (logs.isEmpty()) {
                bodyText(aBox, "暂无记录", 13f)
            } else {
                logs.forEach { it ->
                    aBox.addView(TextView(this).apply {
                        text = "${fmtTime(it.ts)}  [${it.actorName}] ${it.summary}"
                        textSize = 12f
                        setTextColor(AppleStyle.LABEL_SECONDARY)
                        setLineSpacing(dp(2).toFloat(), 1.15f)
                        setPadding(0, dp(4), 0, dp(4))
                    })
                }
            }
        }
    }

    private fun evidenceCount(): Int = EvidenceHub.get(this).repo.listManifests(500).size

    private fun showEvidenceDetail(m: EvidenceManifest) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppleStyle.CARD_BG)
            setPadding(dp(14), dp(8), dp(14), dp(12))
        }
        val radioObj = try { JSONObject(m.locationJson).optJSONObject("radio") } catch (_: Exception) { null }
        val ipJsonObj = try { JSONObject(m.ipInfoJson) } catch (_: Exception) { null }
        val pubIp = ipJsonObj?.optString("publicIp")?.ifBlank { null } ?: m.ipInfoJson
        val ssid = radioObj?.optString("ssid")?.ifBlank { ipJsonObj?.optString("ssid") ?: "" } ?: (ipJsonObj?.optString("ssid") ?: "")
        val bssid = radioObj?.optString("bssid")?.ifBlank { ipJsonObj?.optString("bssid") ?: "" } ?: (ipJsonObj?.optString("bssid") ?: "")

        val sb = StringBuilder()
        sb.appendLine("来源设备：${m.sourceDeviceName}")
        sb.appendLine("采集时间：${fmtTime(m.ts)}")
        sb.appendLine("触发原因：${EvidenceHub.get(this).reasonLabel(m.reason)}   ｜   电量：${m.battery}%")
        if (m.lat != null && m.lon != null) sb.appendLine("GPS 坐标：%.6f, %.6f（±%.0f米）".format(m.lat, m.lon, m.accuracy ?: 0.0)) else sb.appendLine("GPS 坐标：暂缺（可尝试下方基站/Wi-Fi 辅助解析）")
        sb.appendLine("公网 IP：${pubIp.ifBlank { "暂无" }}")
        if (ssid.isNotBlank() || bssid.isNotBlank()) sb.appendLine("Wi-Fi：SSID $ssid   BSSID $bssid")
        sb.append("SIM：${m.simInfoJson}")
        try {
            val pdr = JSONObject(m.locationJson).optString("pdr")
            if (pdr.isNotBlank()) sb.append("\n$pdr")
        } catch (_: Exception) {}
        infoBox(container, sb.toString().trimEnd(), 14f, AppleStyle.LABEL)

        if (m.lat != null && m.lon != null) {
            val locRow = btnRow(container)
            btn(locRow, "查看位置地图", AppleStyle.BtnStyle.PRIMARY, fullWidth = true) {
                showLocationMapDialog(m.lat!!, m.lon!!, m.accuracy, m.sourceDeviceName, m.ts)
            }
            btn(locRow, "复制坐标", AppleStyle.BtnStyle.NEUTRAL) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("坐标", "${m.lat},${m.lon}"))
                toast("已复制坐标 ${m.lat},${m.lon}")
            }
        }

        val repo = EvidenceHub.get(this).repo
        val photos = m.media.filter { it.kind == "photo" }.take(6)
        if (photos.isNotEmpty()) titleText(container, "现场双摄照片（${photos.size} 张）", 15.5f)

        photos.forEach { mi ->
            val f = repo.getMediaFile(m.evidenceId, mi.mediaId)
            if (f != null && f.exists()) {
                val bmp = try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.absolutePath, bounds)
                    val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                    val sample = if (maxDim > 2400) 4 else 2
                    BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                } catch (_: Exception) { null }

                val labelStr = when {
                    mi.fileName.contains("front", ignoreCase = true) -> "前置拍摄（人脸）"
                    mi.fileName.contains("back", ignoreCase = true) -> "后置拍摄（环境）"
                    else -> "现场照片（${mi.fileName}）"
                }

                val photoCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.BG_GROUPED, 12f)
                    setPadding(dp(8), dp(8), dp(8), dp(10))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6); bottomMargin = dp(8)
                    }
                }
                container.addView(photoCard)

                if (bmp != null) {
                    val frame = FrameLayout(this).apply {
                        background = AppleStyle.roundRect(this@FamilyActivity, AppleStyle.BG_GROUPED, 10f)
                        clipToOutline = true
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200))
                    }
                    frame.addView(ImageView(this).apply {
                        setImageBitmap(bmp)
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setBackgroundColor(Color.TRANSPARENT)
                        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    })
                    photoCard.addView(frame)
                } else {
                    bodyText(photoCard, "照片内嵌解码失败，可点击下方按钮用系统相册查看原图。", 13f, AppleStyle.LABEL_SECONDARY)
                }

                photoCard.addView(TextView(this).apply {
                    text = labelStr
                    textSize = 13.5f
                    setTextColor(AppleStyle.LABEL)
                    typeface = AppleStyle.MEDIUM_TYPEFACE
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(0, dp(8), 0, dp(4))
                })
                btn(btnRow(photoCard), "查看原图 / 导出分享", AppleStyle.BtnStyle.TINTED_BLUE, fullWidth = true) { openOrShareImageFile(f) }
            }
        }

        // Audio items with play/pause; all MediaPlayers released on dialog dismiss
        val players = ArrayList<MediaPlayer>()
        m.media.filter { it.kind == "audio" }.forEach { mi ->
            val f = repo.getMediaFile(m.evidenceId, mi.mediaId)
            if (f != null && f.exists()) {
                var mp: MediaPlayer? = null
                var released = false
                val ar = btnRow(container)
                val pb = Button(this)
                AppleStyle.styleButton(pb, AppleStyle.BtnStyle.TINTED_GREEN)
                pb.text = "▶ 播放录音 · ${mi.fileName}"
                ar.addView(pb)
                pb.layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT
                pb.setOnClickListener {
                    try {
                        val current = mp
                        when {
                            current != null && !released && current.isPlaying -> {
                                current.pause()
                                pb.text = "▶ 继续播放录音"
                            }
                            current != null && !released -> {
                                current.start()
                                pb.text = "⏸ 暂停播放"
                            }
                            else -> {
                                val player = MediaPlayer().apply {
                                    setDataSource(f.absolutePath)
                                    prepare()
                                }
                                players.add(player)
                                player.setOnCompletionListener { finished ->
                                    try { finished.release() } catch (_: Exception) {}
                                    players.remove(finished)
                                    released = true
                                    pb.text = "▶ 播放录音 · ${mi.fileName}"
                                }
                                player.start()
                                mp = player
                                released = false
                                pb.text = "⏸ 暂停播放"
                            }
                        }
                    } catch (e: Exception) {
                        toast("播放失败：" + (e.message ?: "音频不可用"))
                    }
                }
            }
        }

        btn(btnRow(container), "用基站+Wi-Fi解析定位（需高德Key）", AppleStyle.BtnStyle.TINTED_ORANGE, fullWidth = true) {
            val key = store.getSetting("amap_key")
            if (key.isBlank()) { toast("请先在「设置体检」里填入高德 Web服务 Key"); return@btn }
            if (radioObj == null) { toast("该证据包内无基站/Wi-Fi指纹数据"); return@btn }
            runIo {
                val r = LocationAndRadio.resolveWithAmap(key, radioObj, m.sourceMemberId)
                if (r != null) "解析成功：%.6f,%.6f 半径约%.0f米 地址：${r.optString("address")}".format(r.getDouble("lat"), r.getDouble("lon"), r.optDouble("accuracy")) else "高德未解析出坐标（Key权限或参数不足）"
            }
        }

        val sv = ScrollView(this).apply { setBackgroundColor(AppleStyle.CARD_BG); addView(container) }
        val dlg = AppleStyle.appleDialogBuilder(this).setTitle("证据详情").setView(sv).setPositiveButton("关闭", null).create()
        dlg.setOnDismissListener {
            players.toList().forEach { p ->
                try { if (p.isPlaying) p.stop() } catch (_: Exception) {}
                try { p.release() } catch (_: Exception) {}
            }
            players.clear()
        }
        dlg.show()
        AppleStyle.styleDialog(dlg)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showLocationMapDialog(lat: Double, lon: Double, accuracy: Double?, name: String, timeMs: Long) {
        val latStr = String.format(Locale.US, "%.6f", lat)
        val lonStr = String.format(Locale.US, "%.6f", lon)
        val hasAcc = accuracy != null && !accuracy.isNaN() && accuracy > 0.0
        val accNum = if (hasAcc) String.format(Locale.US, "%.0f", accuracy) else "未知"
        val accStr = if (hasAcc) "±${accNum} 米" else "未提供精度"
        val timeStr = if (timeMs > 0L) fmtTime(timeMs) else "本机当前定位"

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = AppleStyle.roundRect(this@FamilyActivity, Color.WHITE, 16f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        container.addView(TextView(this).apply {
            text = "设备：$name\n经纬度：$latStr, $lonStr（纬度, 经度）\n定位精度：$accStr  ·  更新时间：$timeStr"
            textSize = 14f
            setTextColor(Color.parseColor("#1C1C1E"))
            setLineSpacing(dp(3).toFloat(), 1.15f)
            setPadding(0, 0, 0, dp(10))
        })

        val webView = android.webkit.WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(340))
        }
        container.addView(webView)

        val html = """
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<style>
html,body{margin:0;padding:0;background:#FFFFFF;font-family:sans-serif;color:#1C1C1E;}
.wrap{padding:4px 0;}
canvas{width:100%;height:236px;display:block;border:1px solid #E5E5EA;border-radius:12px;background:#F7F8FA;box-sizing:border-box;}
.foot{margin-top:8px;font-size:12px;color:#3A3A3C;text-align:center;}
</style>
</head>
<body>
<div class="wrap">
<canvas id="map"></canvas>
<div class="foot">经纬度：$lonStr, $latStr（经度, 纬度） ｜ 精度：$accStr</div>
<div class="foot">离线坐标网格示意图（红点为目标位置，圆圈为精度范围）</div>
</div>
<script>
(function(){
  var c = document.getElementById('map');
  function draw(){
    var w = c.clientWidth || 300;
    var h = 236;
    var dpr = window.devicePixelRatio || 1;
    c.width = w * dpr; c.height = h * dpr;
    var ctx = c.getContext('2d');
    ctx.scale(dpr, dpr);
    ctx.fillStyle = '#F7F8FA';
    ctx.fillRect(0, 0, w, h);
    ctx.strokeStyle = '#E1E3E6';
    ctx.lineWidth = 1;
    for (var x = 0; x <= w; x += 24) { ctx.beginPath(); ctx.moveTo(x, 0); ctx.lineTo(x, h); ctx.stroke(); }
    for (var y = 0; y <= h; y += 24) { ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(w, y); ctx.stroke(); }
    ctx.strokeStyle = '#D5D9E0'; ctx.lineWidth = 5;
    ctx.beginPath(); ctx.moveTo(0, h/2); ctx.lineTo(w, h/2); ctx.stroke();
    ctx.beginPath(); ctx.moveTo(w/2, 0); ctx.lineTo(w/2, h); ctx.stroke();
    var r = 50;
    ctx.fillStyle = 'rgba(0,122,255,0.14)';
    ctx.strokeStyle = 'rgba(0,122,255,0.45)'; ctx.lineWidth = 2;
    ctx.beginPath(); ctx.arc(w/2, h/2, r, 0, Math.PI*2); ctx.fill(); ctx.stroke();
    ctx.fillStyle = '#FF3B30'; ctx.strokeStyle = '#FFFFFF'; ctx.lineWidth = 3;
    ctx.beginPath(); ctx.arc(w/2, h/2, 9, 0, Math.PI*2); ctx.fill(); ctx.stroke();
    ctx.fillStyle = '#636366'; ctx.font = '11px sans-serif';
    ctx.fillText('离线网格示意 · 精度范围 $accStr', 10, h - 10);
  }
  draw();
})();
</script>
</body>
</html>
        """.trimIndent()
        webView.loadDataWithBaseURL("https://localhost/", html, "text/html", "utf-8", null)

        btn(btnRow(container), "用浏览器打开网页版地图（不用装地图App）", AppleStyle.BtnStyle.TINTED_BLUE, fullWidth = true) {
            val url = "https://uri.amap.com/marker?position=" + lon + "," + lat + "&name=" + Uri.encode("设备位置") + "&src=familyguard&coordinate=gaode&callnative=0"
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("坐标", "$latStr,$lonStr"))
                    toast("打开网页地图失败，已自动复制坐标：$latStr,$lonStr")
                } catch (_: Exception) {
                    toast("打开网页地图失败，请手动复制坐标：$latStr,$lonStr")
                }
            }
        }
        btn(btnRow(container), "复制坐标", AppleStyle.BtnStyle.NEUTRAL, fullWidth = true) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("坐标", "$latStr,$lonStr"))
            toast("已复制坐标 $latStr,$lonStr")
        }

        val d = AppleStyle.appleDialogBuilder(this).setTitle("位置地图").setView(container).setPositiveButton("关闭", null).create()
        d.setOnDismissListener {
            try { webView.destroy() } catch (_: Exception) {}
        }
        d.show()
        AppleStyle.styleDialog(d)
    }

    private fun openOrShareImageFile(f: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.family.fileprovider", f)
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, "查看证据照片"))
        } catch (e: Exception) {
            toast("打开失败：" + e.message)
        }
    }

    // ---------------- Tab 3: Settings & Doctor ----------------
    private fun rebuildSettingsPanel() {
        if (!this::settingsBox.isInitialized) return
        settingsBox.removeAllViews()
        buildSettingsPanel(settingsBox)
    }

    private fun buildSettingsPanel(box: LinearLayout) {
        groupHeader(box, "权限与系统防护")
        val c1 = card(box)
        titleText(c1, "① 权限、Device Owner 与保活设置")
        bodyText(c1, "当前锁机能力：" + LockPolicyRules.labelForLevel(LockController.lockCapabilityLevel(this)), 12.5f)
        btn(btnRow(c1), "九大类权限管理（手动去系统开启）", AppleStyle.BtnStyle.SUCCESS, fullWidth = true) {
            com.neubofy.veto.family.permissions.PermissionCenterActivity.start(this)
        }
        btn(btnRow(c1), "检测开启项是否完成", AppleStyle.BtnStyle.TINTED_BLUE, fullWidth = true) {
            com.neubofy.veto.family.permissions.PermissionCenterActivity.start(this)
        }
        bodyText(c1, "九大类权限按 Android 版本与厂商分派：全部由你手动在系统弹窗或系统设置页确认开启，页面返回自动实时刷新，撤销权限自动识别。", 13f)
        val bRow1 = btnRow(c1)
        btn(bRow1, "一键申请运行时权限", AppleStyle.BtnStyle.PRIMARY) { requestAllRuntimePermissions() }
        btn(bRow1, "Veto 权限管理页", AppleStyle.BtnStyle.TINTED_BLUE) {
            startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_FRAGMENT, "PERMISSIONS"))
        }
        val bRow2 = btnRow(c1)
        btn(bRow2, "电池优化白名单", AppleStyle.BtnStyle.TINTED_GREEN) {
            try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
        }
        btn(bRow2, "DND 勿扰访问权限", AppleStyle.BtnStyle.TINTED_GREEN) {
            try { startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) } catch (_: Exception) {}
        }
        val bRow3 = btnRow(c1)
        btn(bRow3, "厂商自启动/后台设置", AppleStyle.BtnStyle.NEUTRAL) { openOemAutoStartSettings() }
        btn(bRow3, "立即体检 Doctor", AppleStyle.BtnStyle.TINTED_ORANGE) {
            val r = TriggerCoordinator.get(this).runDoctorReport()
            val tv = TextView(this).apply {
                text = r
                textSize = 14f
                setTextColor(AppleStyle.LABEL)
                setLineSpacing(dp(3).toFloat(), 1.15f)
                setPadding(dp(20), dp(8), dp(20), dp(12))
                setTextIsSelectable(true)
            }
            val sv = ScrollView(this).apply { setBackgroundColor(AppleStyle.CARD_BG); addView(tv) }
            val d = AppleStyle.appleDialogBuilder(this).setTitle("每日体检报告").setView(sv).setPositiveButton("好", null).create()
            d.show()
            AppleStyle.styleDialog(d)
        }
        bodyText(c1, "ADB 一键命令（首次连接电脑开启 USB 调试后执行，可复制）：", 12.5f)
        infoBox(c1, "1) 设 Device Owner（需先退出全部账号/关闭双开访客）：\nadb shell dpm set-device-owner com.neubofy.veto/com.neubofy.veto.receiver.DeviceAdminReceiver\n\n2) 授予写安全设置权限（远程强开定位等）：\nadb shell pm grant com.neubofy.veto android.permission.WRITE_SECURE_SETTINGS\n\n3) 绿点实验（非root不保证所有ROM生效）：\nadb shell cmd device_config put privacy camera_mic_icons_enabled false", 12f, AppleStyle.LABEL)
        btn(btnRow(c1), "复制全部 ADB 命令", AppleStyle.BtnStyle.NEUTRAL, fullWidth = true) {
            val cmds = "adb shell dpm set-device-owner com.neubofy.veto/com.neubofy.veto.receiver.DeviceAdminReceiver\nadb shell pm grant com.neubofy.veto android.permission.WRITE_SECURE_SETTINGS\nadb shell cmd device_config put privacy camera_mic_icons_enabled false"
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("adb", cmds))
            toast("ADB 命令已复制")
        }

        groupHeader(box, "无障碍辅助防护")
        val a11yCard = card(box) // a11y_card
        titleText(a11yCard, "无障碍辅助防护（补 DO 够不到的界面层）")
        val a11ySys = com.neubofy.veto.family.a11y.FamilyA11yService.isEnabledInSettings(this)
        val a11yConn = com.neubofy.veto.family.a11y.FamilyA11yService.isConnected
        val stRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(8))
        }
        a11yCard.addView(stRow)
        stRow.addView(AppleStyle.makeBadge(this, "系统开关：${if (a11ySys) "已开" else "未开"}", if (a11ySys) AppleStyle.TINT_GREEN_BG else AppleStyle.TINT_ORANGE_BG, if (a11ySys) AppleStyle.GREEN_TEXT else AppleStyle.ORANGE_TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
        })
        stRow.addView(AppleStyle.makeBadge(this, "服务连接：${if (a11yConn) "正常" else "未连接"}", if (a11yConn) AppleStyle.TINT_GREEN_BG else AppleStyle.TINT_ORANGE_BG, if (a11yConn) AppleStyle.GREEN_TEXT else AppleStyle.ORANGE_TEXT))
        bodyText(a11yCard, "作用：①锁屏人脸失败提示触发双摄/定位/录音无声取证发全家；②锁机/防盗态拦截软件关机弹窗、下拉状态栏与偷进设置页（被拦截并自动取证上报）；③仅防盗辅助监听，不代点任何权限按钮。\n边界：无法拦截长按10秒硬件断电；人脸失败提示文字随ROM不同，需真机实测命中率。", 13f)
        val aR1 = btnRow(a11yCard)
        btn(aR1, "手动开启无障碍辅助", AppleStyle.BtnStyle.SUCCESS) {
            val ok = com.neubofy.veto.family.a11y.FamilyA11yService.isEnabledInSettings(this)
            if (ok) {
                store.putSetting("a11y_desired", "1")
                toast("无障碍已手动开启。")
                rebuildSettingsPanel()
            } else {
                val d = AppleStyle.appleDialogBuilder(this)
                    .setTitle("需要开启无障碍服务")
                    .setMessage("已为你跳到系统无障碍设置页：\n1) 找到「家庭守护安全辅助」并打开开关。\n2) Android 13+ 若提示「受限制的设置」：先退回「应用信息」页 → 右上角 ⋮ →「允许受限制的设置」再回来开启。\n3) 最省事：插电脑跑装机脚本会自动用 ADB 开启（无需手动点）。\n\n也可复制下方 ADB 命令：\nadb shell settings put secure enabled_accessibility_services com.neubofy.veto/com.neubofy.veto.family.a11y.FamilyA11yService\nadb shell settings put secure accessibility_enabled 1")
                    .setPositiveButton("去系统设置") { _, _ ->
                        store.putSetting("a11y_desired", "1"); com.neubofy.veto.family.a11y.FamilyA11yService.openA11ySettings(this)
                    }
                    .setNeutralButton("复制 ADB 命令") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("a11y", "adb shell settings put secure enabled_accessibility_services com.neubofy.veto/com.neubofy.veto.family.a11y.FamilyA11yService\nadb shell settings put secure accessibility_enabled 1"))
                        toast("已复制 ADB 命令")
                    }
                    .setNegativeButton("取消", null).create()
                d.show()
                AppleStyle.styleDialog(d)
            }
        }
        btn(aR1, "手动弹系统权限申请框", AppleStyle.BtnStyle.PRIMARY) {
            requestAllRuntimePermissions()
        }
        val pdCb = AppleStyle.makeCheckBox(
            this,
            "日常未锁机时也拦截「软件关机弹窗」（默认关，开启可能影响正常关机操作）",
            store.getSetting("a11y_power_guard_daily", "0") == "1"
        )
        pdCb.setOnCheckedChangeListener { _, v -> store.putSetting("a11y_power_guard_daily", if (v) "1" else "0") }
        a11yCard.addView(pdCb)
        btn(btnRow(a11yCard), "刷新状态 / 停止无障碍体检告警", AppleStyle.BtnStyle.NEUTRAL, fullWidth = true) {
            if (store.getSetting("a11y_desired", "0") == "1" && !com.neubofy.veto.family.a11y.FamilyA11yService.isConnected) {
                store.putSetting("a11y_desired", "0")
            }
            rebuildSettingsPanel()
            toast("已刷新；未开启期望时 Doctor 不将无障碍计为异常")
        }

        groupHeader(box, "直连网络")
        val c2 = card(box)
        titleText(c2, "② 直连网络与手动 IP 配对")
        infoBox(c2, "本机直连地址（同 Wi-Fi 可直接连；Tailscale 登录后显示 100.x 地址）：\n" + (engine.ownUrls().joinToString("\n") + (engine.tailscaleIp()?.let { "\nTailscale: http://$it:${engine.serverPort}" } ?: "")), 12.5f)
        val ipEt = input(c2, "手动添加对方 IP:端口（例如 192.168.1.88:18765 或 100.x.x.x:18765）")
        btn(btnRow(c2), "添加并测试连通", AppleStyle.BtnStyle.PRIMARY, fullWidth = true) {
            val u = store.normalizeUrl(ipEt.text.toString()) ?: ""
            if (u.isBlank()) { toast("地址格式不对"); return@btn }
            store.addManualUrl(u)
            runIo {
                val r = com.neubofy.veto.family.net.PeerClient.get(u, "/api/v1/ping", 2500, 5000)
                if (r != null && r.code == 200) {
                    val o = JSONObject(String(r.body))
                    store.learnPeerUrls(o.optString("memberId"), listOf(u))
                    "连通成功！对方设备：" + o.optString("deviceName")
                } else "已添加，但暂时没连上（检查同一Wi-Fi或Tailscale）"
            }
        }

        groupHeader(box, "恢复与中继网络")
        val recCard = card(box)
        titleText(recCard, "本机专用恢复密码与审批收件箱")
        bodyText(recCard, "恢复密码仅保存在本机（PBKDF2 120,000 次，永不同步）。锁机后输入正确密码只会向家人提交申请，需另一白名单家人审批才解锁。待审批申请显示在「设备互助」页顶部审批卡。", 12.5f)
        btn(btnRow(recCard), "设置 / 修改本机恢复密码", AppleStyle.BtnStyle.PRIMARY, fullWidth = true) { promptRecoveryPasswordSetup() }

        val relayCard = card(box)
        titleText(relayCard, "公网中继（跨网必备）")
        val relayStatusTv = infoBox(relayCard, "中继状态：" + RelayManager.get(this).statusText(), 12.5f)
        val relayUrlEt = input(relayCard, "中继 URL（如 https://域名 或 https://IP:端口/前缀）", store.getRelayBaseUrl())
        val hasRelayToken = store.relayToken().isNotBlank()
        val relayTokenEt = input(relayCard, if (hasRelayToken) "令牌（已加密保存，留空保持不变）" else "中继令牌（首次必填）", password = true)
        val relayPinEt = input(relayCard, "证书 SHA-256 pin（可选，64 位十六进制）", store.relayCertSha256())
        val insecureCb = AppleStyle.makeCheckBox(this, "允许联调明文 HTTP（仅限内网或调试，开启降低安全性）", store.allowInsecureRelayHttp())
        relayCard.addView(insecureCb)
        insecureCb.setOnCheckedChangeListener { _, checked ->
            if (checked) toast("警告：HTTP 明文连接可能被窃听或篡改，正式使用请用 HTTPS 与强令牌")
        }
        bodyText(relayCard, "局域网直连优先保留；跨 Wi-Fi/移动数据靠中继主动出站 HTTPS。锁机/解锁指令 120 秒有效，断网时不可保证即时锁机送达。", 12.5f)
        fun saveRelayConfigFromInputs(): Boolean {
            val rawUrl = relayUrlEt.text.toString().trim()
            val pin = relayPinEt.text.toString().trim()
            val allowHttp = insecureCb.isChecked
            if (pin.isNotEmpty() && !pin.matches(Regex("^[0-9a-fA-F]{64}$"))) {
                toast("证书 SHA-256 pin 须为 64 位十六进制或留空")
                return false
            }
            if (rawUrl.isNotEmpty() && RelayUrlRules.normalize(rawUrl, allowHttp) == null) {
                toast("中继 URL 不合法或明文 HTTP 不被允许（公网请用 HTTPS）")
                return false
            }
            val tokenTrim = relayTokenEt.text.toString().trim()
            try {
                store.setRelayConfig(rawUrl, tokenTrim, pin, allowHttp)
            } catch (e: IllegalArgumentException) {
                toast("保存失败：" + (e.message ?: "中继地址无效"))
                return false
            }
            RelayManager.get(this).apply {
                stop()
                start()
                kickPoll()
            }
            relayStatusTv.text = "中继状态：" + RelayManager.get(this).statusText()
            return true
        }
        btn(btnRow(relayCard), "保存中继配置", AppleStyle.BtnStyle.PRIMARY) {
            if (saveRelayConfigFromInputs()) toast("中继配置已保存")
        }
        btn(btnRow(relayCard), "测试连接", AppleStyle.BtnStyle.TINTED_BLUE) {
            if (saveRelayConfigFromInputs()) {
                relayStatusTv.text = "中继状态：正在测试中…"
                RelayManager.get(this).testConnection { msg ->
                    runOnUiThread {
                        relayStatusTv.text = "中继测试：" + msg + "\n" + RelayManager.get(this).statusText()
                    }
                }
            }
        }

        groupHeader(box, "通知与定位服务")
        val c3 = card(box)
        titleText(c3, "③ 外部证据邮箱、群推送与自定义服务器（均无需电脑在线）")
        caption(c3, "证据邮件投递（SMTP）")
        val smtpHost = input(c3, "SMTP 服务器（QQ:smtp.qq.com / 163:smtp.163.com）", store.getSetting("smtp_host", "smtp.qq.com"))
        val smtpUser = input(c3, "专用邮箱账号（建议新注册只收告警的干净邮箱）", store.getSetting("smtp_user"))
        val smtpPass = input(c3, "SMTP 授权码（不是登录密码）", store.getSetting("smtp_pass"))
        val smtpTo = input(c3, "收件邮箱（留空=自己发给自己最防风控）", store.getSetting("smtp_to"))
        val sr = btnRow(c3)
        btn(sr, "保存邮箱设置", AppleStyle.BtnStyle.PRIMARY) {
            store.putSetting("smtp_host", smtpHost.text.toString().trim())
            store.putSetting("smtp_user", smtpUser.text.toString().trim())
            store.putSetting("smtp_pass", smtpPass.text.toString().trim())
            store.putSetting("smtp_to", smtpTo.text.toString().trim())
            toast("邮箱配置已保存（密钥加密仅本机保存）")
        }
        btn(sr, "发测试邮件", AppleStyle.BtnStyle.TINTED_GREEN) {
            runIo { OutboundNotifiers.sendEvidenceEmail(this@FamilyActivity, store, "邮箱通道测试", "家庭专用邮箱投递链路正常。", emptyList(), "test_mail", force = true) }
        }

        wSpace(c3)
        caption(c3, "Webhook、自定义服务器与高德 Key")
        val whEt = input(c3, "企业微信群机器人 / 通用 Webhook URL（可选）", store.getSetting("webhook_url"))
        val svEt = input(c3, "自定义证据服务器地址（可选，自动AES加密上传，如 http://IP:8765）", store.getSetting("custom_evidence_server"))
        val amapEt = input(c3, "高德 Web服务 API Key（可选，用于无GPS时基站/Wi-Fi定位）", store.getSetting("amap_key"))
        btn(btnRow(c3), "保存 Webhook / 服务器 / 高德Key", AppleStyle.BtnStyle.PRIMARY) {
            store.putSetting("webhook_url", whEt.text.toString().trim())
            store.putSetting("custom_evidence_server", svEt.text.toString().trim())
            store.putSetting("amap_key", amapEt.text.toString().trim())
            toast("已保存")
        }
        btn(btnRow(c3), "测试 Webhook 推送", AppleStyle.BtnStyle.TINTED_GREEN) {
            runIo { OutboundNotifiers.sendWebhook(store, "家庭守护测试", "群推送通道正常，时间 ${fmtTime(System.currentTimeMillis())}", "test_wh", force = true) }
        }

        groupHeader(box, "触发器与事前预防")
        val c4 = card(box)
        titleText(c4, "④ 触发器与事前预防开关")
        fun toggleRow(label: String, key: String, defaultOn: Boolean): CheckBox {
            val cb = AppleStyle.makeCheckBox(this, label, store.getSetting(key, if (defaultOn) "1" else "0") == "1")
            cb.setOnCheckedChangeListener { _, v -> store.putSetting(key, if (v) "1" else "0") }
            c4.addView(cb)
            return cb
        }
        toggleRow("拔 SIM / 换非绑定 SIM 自动锁机（离线本机触发）", "sim_lock_auto", true)
        c4.addView(AppleStyle.makeSeparator(this))
        toggleRow("警戒/锁机状态后台 60s 分段循环录音（自动重开）", "continuous_audio_enabled", true)
        c4.addView(AppleStyle.makeSeparator(this))
        toggleRow("锁机时自动拨打预设家人电话（走语音信道不吃流量）", "autocall_enabled", false)
        val callNumsEt = input(c4, "自动电话白名单号码（逗号分隔，仅限预设号码可拨）", store.getSetting("autocall_numbers"))
        val contactEt = input(c4, "锁屏联系电话（原生锁屏兜底/通报页显示）", store.contactPhones())
        c4.addView(AppleStyle.makeSeparator(this))
        toggleRow("蓝牙信任物离身提醒（断连时本机响铃20秒并通知家人）", "beacon_guard_enabled", false)
        val macEt = input(c4, "信任蓝牙 MAC（或点下方选择已配对设备）", store.getSetting("beacon_mac"))
        btn(btnRow(c4), "从已配对蓝牙设备选择", AppleStyle.BtnStyle.TINTED_BLUE) {
            pickBondedBluetooth(macEt)
        }
        btn(btnRow(c4), "保存以上开关与号码", AppleStyle.BtnStyle.PRIMARY, fullWidth = true) {
            store.putSetting("autocall_numbers", callNumsEt.text.toString().trim())
            store.setContactPhones(contactEt.text.toString().trim())
            store.putSetting("beacon_mac", macEt.text.toString().trim())
            LockController.applyLockScreenOwnerInfo(this)
            toast("开关与号码已保存")
        }

        groupHeader(box, "SIM 基线与实战演练")
        val c5 = card(box)
        titleText(c5, "⑤ 防误锁与实战演练")
        btn(btnRow(c5), "将当前 SIM 设为信任基线（需家庭口令）", AppleStyle.BtnStyle.SUCCESS, fullWidth = true) {
            promptFamilyPasscodeInput("确认家庭口令后更新 SIM 基线") { ok ->
                if (ok) {
                    store.updateSimBaseline(SimInfoReader.currentSimFingerprint(this))
                    toast("当前 SIM 已设为信任基线")
                }
            }
        }
        btn(btnRow(c5), "发送一次实战演练证据包（前后照片+定位给全家）", AppleStyle.BtnStyle.TINTED_ORANGE, fullWidth = true) {
            runIo {
                EvidenceHub.get(this@FamilyActivity).triggerPipeline(this@FamilyActivity, "remote_photo", "manual_drill_" + System.currentTimeMillis(), force = true, includeAudioSnippet = false)
            }
        }
    }

    private fun wSpace(p: LinearLayout) {
        p.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8))
        })
    }

    private fun pickBondedBluetooth(macEt: EditText) {
        try {
            if (Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN), 9912)
                toast("已请求蓝牙权限，授权后再点一次")
                return
            }
            val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val bonded = bm.adapter?.bondedDevices?.toList() ?: emptyList()
            if (bonded.isEmpty()) { toast("手机当前没有已配对的蓝牙设备"); return }
            val names = bonded.map { "${it.name ?: "未知"} (${it.address})" }.toTypedArray()
            val d = AppleStyle.appleDialogBuilder(this).setTitle("选择信任蓝牙设备（手表/手环/耳机）").setItems(names) { _, which ->
                macEt.setText(bonded[which].address)
            }.create()
            d.show()
            AppleStyle.styleDialog(d)
        } catch (e: Exception) { toast("读取蓝牙设备失败：" + e.message) }
    }

    private fun requestAllRuntimePermissions() {
        val list = ArrayList<String>()
        list.add(Manifest.permission.CAMERA)
        list.add(Manifest.permission.RECORD_AUDIO)
        list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        list.add(Manifest.permission.READ_PHONE_STATE)
        list.add(Manifest.permission.READ_PHONE_NUMBERS)
        list.add(Manifest.permission.CALL_PHONE)
        list.add(Manifest.permission.ANSWER_PHONE_CALLS)
        if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= 31) { list.add(Manifest.permission.BLUETOOTH_CONNECT); list.add(Manifest.permission.BLUETOOTH_SCAN) }
        runtimePermsLauncher.launch(list.toTypedArray())
    }

    private fun openOemAutoStartSettings() {
        val intents = listOf(
            Intent().setComponent(android.content.ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent().setComponent(android.content.ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
            Intent().setComponent(android.content.ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
            Intent().setComponent(android.content.ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
            Intent().setComponent(android.content.ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity")),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        )
        for (i in intents) {
            try { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i); toast("请找到本应用并允许自启动/后台运行"); return } catch (_: Exception) {}
        }
    }

    private fun makeQrBitmap(content: String, size: Int): Bitmap {
        val bits = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        for (y in 0 until size) for (x in 0 until size) {
            bmp.setPixel(x, y, if (bits.get(x, y)) Color.BLACK else Color.WHITE)
        }
        return bmp
    }
}
