/*
 * FamilyGuard Phase 1 - 九大类权限实时管理界面（手动授权 + 返回/轮询实时刷新 + 撤销识别）
 * License: GNU General Public License v3.0 (GPL-3.0)
 */
package com.neubofy.veto.family.permissions

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.lock.LockController
import com.neubofy.veto.family.ui.AppleStyle

class PermissionCenterActivity : Activity() {

    companion object {
        private const val HONEST_BANNER =
            "第 1～7 类由系统 API 实时检测，系统里撤销后会立即识别；第 8 类厂商自启动与第 9 类小米后台弹出界面系统不提供查询接口，" +
                "仅以你的手动确认与确认时间为准（不是系统自动检测结果），清除应用数据或再次进入设置页后需重新确认。本软件不自动点击、不虚报系统检测。"

        fun start(ctx: android.content.Context) {
            ctx.startActivity(android.content.Intent(ctx, PermissionCenterActivity::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var container: LinearLayout
    private lateinit var bannerText: TextView
    private lateinit var summaryText: TextView
    @Volatile private var lastSnapshot: String = ""

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshAll(manualRefresh = false)
            handler.postDelayed(this, 2500L) // 前台每 2.5 秒实时检测：设置返回或撤销权限均能立即识别
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (FamilyStore.get(this).isLocked) {
            LockController.launchLockScreen(this)
            finish()
            return
        }
        window.statusBarColor = AppleStyle.BG_GROUPED
        window.navigationBarColor = AppleStyle.BG_GROUPED
        window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppleStyle.BG_GROUPED)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(10))
        }
        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val backTv = TextView(this).apply {
            text = "← 返回"
            textSize = 15f
            setTextColor(Color.parseColor("#007AFF"))
            setPadding(0, dp(4), dp(16), dp(4))
            setOnClickListener { finish() }
        }
        val titleTv = TextView(this).apply {
            text = "九大类权限管理"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(AppleStyle.LABEL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(backTv)
        topRow.addView(titleTv)
        header.addView(topRow)

        summaryText = TextView(this).apply {
            textSize = 14f
            setTextColor(AppleStyle.LABEL_SECONDARY)
            setPadding(0, dp(8), 0, dp(4))
        }
        header.addView(summaryText)

        bannerText = TextView(this).apply {
            textSize = 13f
            setTextColor(AppleStyle.GREEN_TEXT)
            background = AppleStyle.roundRect(this@PermissionCenterActivity, AppleStyle.TINT_GREEN_BG, 10f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            text = HONEST_BANNER
        }
        header.addView(bannerText)

        val refreshBtn = TextView(this).apply {
            text = "检测开启项是否完成（立即刷新）"
            textSize = 16f
            gravity = Gravity.CENTER
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(12), 0, dp(12))
            background = AppleStyle.roundRect(this@PermissionCenterActivity, Color.parseColor("#007AFF"), 12f)
            backgroundTintList = null
            setOnClickListener { refreshAll(manualRefresh = true) }
        }
        val rlp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        rlp.topMargin = dp(10)
        header.addView(refreshBtn, rlp)
        root.addView(header)

        val scroll = ScrollView(this)
        container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(14), dp(24)) }
        scroll.addView(container)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        refreshAll(manualRefresh = true)
    }

    override fun onResume() {
        super.onResume()
        if (FamilyStore.get(this).isLocked) {
            LockController.launchLockScreen(this)
            finish()
            return
        }
        // 从系统设置返回时立即刷新状态
        refreshAll(manualRefresh = false)
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(pollRunnable, 2500L)
    }

    override fun onPause() {
        handler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // 系统弹窗关闭后立即检测授权或拒绝结果（不重复自动弹窗，由用户决定是否再点）
        refreshAll(manualRefresh = false)
    }

    private fun refreshAll(manualRefresh: Boolean) {
        if (isFinishing || isDestroyed) return
        val all = try { PermissionCatalog.evaluateAll(this) } catch (e: Exception) {
            bannerText.text = "状态读取异常：" + (e.message ?: "")
            return
        }
        val (sysGranted, manualConfirmed, total) = PermissionPolicyEngine.computeReadyBreakdown(all)
        val ready = sysGranted + manualConfirmed
        val timeStr = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())
        summaryText.text = "九大类已就绪：$ready / $total 类（系统检测 $sysGranted 类 + 手动确认 $manualConfirmed 类） · 更新 $timeStr" +
            if (manualRefresh) "（刚刚手动刷新）" else "（第 8/9 类为手动确认状态）"
        bannerText.text = HONEST_BANNER
        val snap = all.joinToString("|") { c -> c.category.name + ":" + c.overall.name + ":" + c.subItems.joinToString(",") { it.key + "=" + it.state.name + it.requestKind.name + it.detail } }
        if (snap == lastSnapshot) return // 状态未变不重排列表，保持用户当前滚动位置
        lastSnapshot = snap
        renderCategories(all)
    }

    private fun renderCategories(all: List<CategoryPermissionState>) {
        container.removeAllViews()
        for (catState in all) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = AppleStyle.roundRect(this@PermissionCenterActivity, Color.WHITE, 14f)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                lp.bottomMargin = dp(12)
                layoutParams = lp
            }

            val headRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val title = TextView(this).apply {
                text = "${catState.category.order}. ${catState.category.title}"
                textSize = 17f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(AppleStyle.LABEL)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val badgeLabel = when (catState.overall) {
                GrantState.GRANTED -> "✅ " + catState.overall.label
                GrantState.NOT_APPLICABLE -> "➖ 无需开启"
                GrantState.MANUAL_CONFIRMED -> "✅ " + catState.overall.label
                GrantState.PARTIAL -> "⚠️ 部分开启"
                GrantState.MANUAL_CONFIRM_NEEDED -> "✋ 待手动确认"
                else -> "❌ " + catState.overall.label
            }
            val badge = TextView(this).apply {
                text = badgeLabel
                textSize = 12.5f
                val good = catState.overall.countsAsReady
                setTextColor(if (good) AppleStyle.GREEN_TEXT else AppleStyle.ORANGE_TEXT)
                background = AppleStyle.roundRect(this@PermissionCenterActivity,
                    if (good) AppleStyle.TINT_GREEN_BG else AppleStyle.TINT_ORANGE_BG, 12f)
                setPadding(dp(10), dp(4), dp(10), dp(4))
            }
            headRow.addView(title)
            headRow.addView(badge)
            card.addView(headRow)

            for (sub in catState.subItems) {
                val subRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(10), 0, dp(2)) }
                val isResetRow = sub.requestKind == RequestKind.MANUAL_CONFIRM_RESET
                val icon = when (sub.state) {
                    GrantState.GRANTED, GrantState.MANUAL_CONFIRMED -> "✅"
                    GrantState.NOT_APPLICABLE -> "➖"
                    GrantState.PARTIAL -> "⚠️"
                    GrantState.MANUAL_CONFIRM_NEEDED -> "✋"
                    else -> "❌"
                }
                val t1 = TextView(this).apply {
                    text = if (isResetRow) "↺ ${sub.label}" else "$icon ${sub.label} — ${sub.state.label}"
                    textSize = 14.5f
                    setTextColor(if (isResetRow) AppleStyle.ORANGE_TEXT else if (sub.state.countsAsReady) AppleStyle.LABEL else Color.parseColor("#C93400"))
                }
                subRow.addView(t1)
                if (sub.detail.isNotBlank()) {
                    val d = TextView(this).apply {
                        text = sub.detail
                        textSize = 12.5f
                        setTextColor(AppleStyle.LABEL_SECONDARY)
                        setPadding(0, dp(2), 0, 0)
                    }
                    subRow.addView(d)
                }
                card.addView(subRow)
            }

            for (actionSub in catState.subItems.filter { it.requestKind != RequestKind.NONE }) {
                val btnLabel = when (actionSub.requestKind) {
                    RequestKind.VENDOR_SETTINGS_PAGE -> "去系统设置手动开启：${catState.category.title}"
                    RequestKind.MANUAL_CONFIRM_MARK ->
                        if (actionSub.state == GrantState.MANUAL_CONFIRMED) "刷新手动确认时间（我已核对已开启）" else "我已在设置中开启，点击确认"
                    RequestKind.MANUAL_CONFIRM_RESET -> "未开启 / 重置手动确认"
                    RequestKind.DO_GUIDE -> "查看可选 Device Owner 手动激活说明"
                    RequestKind.RUNTIME_PERMISSION -> "去系统授权（弹原生权限框）：${actionSub.label}"
                    RequestKind.A11Y_SETTINGS_MANUAL -> "去系统无障碍设置手动开启"
                    else -> "去系统设置手动开启：${actionSub.label}"
                }
                val btnColor = if (actionSub.requestKind == RequestKind.MANUAL_CONFIRM_RESET) Color.parseColor("#FF9500") else Color.parseColor("#007AFF")
                val b = TextView(this).apply {
                    text = btnLabel
                    textSize = 14.5f
                    gravity = Gravity.CENTER
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    setPadding(dp(8), dp(11), dp(8), dp(11))
                    background = AppleStyle.roundRect(this@PermissionCenterActivity, btnColor, 10f)
                    backgroundTintList = null
                    val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    lp.topMargin = dp(10)
                    layoutParams = lp
                    setOnClickListener { handleAction(catState.category, actionSub) }
                }
                card.addView(b)
            }
            container.addView(card)
        }
    }

    private fun handleAction(category: PermissionCategory, sub: SubPermissionState) {
        when (sub.requestKind) {
            RequestKind.MANUAL_CONFIRM_MARK, RequestKind.MANUAL_CONFIRM_RESET -> {
                PermissionCatalog.performManualAction(this, category, sub)
                refreshAll(manualRefresh = false)
            }
            RequestKind.DO_GUIDE -> {
                val d = AppleStyle.appleDialogBuilder(this).setTitle("可选 Device Owner（最高防拆）说明")
                    .setMessage("Device Owner 为可选增强项（不影响本页九大类就绪判定）。\n\n手动激活方式（需手机无已登录账号、无多用户/分身占用）：\n1. 用 USB 连接电脑并开启 USB 调试；\n2. 在电脑终端手动执行：\nadb shell dpm set-device-owner com.neubofy.veto/com.neubofy.veto.receiver.DeviceAdminReceiver\n\n普通「设备管理员」请直接点卡片里的激活按钮即可由你手动激活，无需电脑。")
                    .setPositiveButton("知道了", null).create()
                d.show()
                AppleStyle.styleDialog(d)
            }
            else -> {
                val guide = when (sub.requestKind) {
                    RequestKind.A11Y_SETTINGS_MANUAL -> "接下来跳转到系统「无障碍」设置页，请你本人找到「家庭守护安全辅助」手动打开开关。\n\n注意：Android 13 及以上若开关灰色提示「受限制的设置」，请先返回系统「应用信息」页 → 右上角菜单 → 手动选择「允许受限制的设置」，再回来手动开启。软件不会自动点击或代开。"
                    RequestKind.RUNTIME_PERMISSION -> "接下来会弹出系统原生权限授权框（或按 Android 规则进入位置设置页），请你本人手动点击「允许」。\n" + if (sub.key == "loc_bg") "提示：这是后台定位阶段，请在系统页面手动选择「始终允许」。" else ""
                    RequestKind.VENDOR_SETTINGS_PAGE -> "接下来跳转厂商权限设置页，请你本人手动找到「家庭守护」并打开对应开关（自启动/后台弹出界面）。\n打开后回到本页，点「确认」标记即可。"
                    else -> "接下来跳转对应系统设置页，请你本人手动开启对应权限开关。完成后返回本页会自动刷新状态。"
                }
                val d = AppleStyle.appleDialogBuilder(this).setTitle(sub.label).setMessage(guide)
                    .setPositiveButton("前往系统页 / 弹窗") { _, _ ->
                        try { PermissionCatalog.performManualAction(this, category, sub) } catch (e: Exception) {
                            bannerText.text = "无法打开系统设置页：" + (e.message ?: "")
                        }
                    }
                    .setNegativeButton("取消", null).create()
                d.show()
                AppleStyle.styleDialog(d)
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
