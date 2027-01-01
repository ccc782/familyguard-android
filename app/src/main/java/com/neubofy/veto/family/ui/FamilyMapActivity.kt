package com.neubofy.veto.family.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.neubofy.veto.family.core.CoordConvert
import com.neubofy.veto.family.core.EvidenceHub
import com.neubofy.veto.family.core.FamilyEngine
import com.neubofy.veto.family.core.FamilyMapModel
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.core.MapPoint
import com.neubofy.veto.family.core.LockPolicyRules
import com.neubofy.veto.family.lock.LockController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全家实时总地图：高德 JS API（WebView）+ 离线 Canvas 兜底，集中查看与操作全家手机位置。
 */
class FamilyMapActivity : Activity() {
    companion object {
        fun start(ctx: Context) {
            ctx.startActivity(Intent(ctx, FamilyMapActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var store: FamilyStore
    private lateinit var engine: FamilyEngine
    private lateinit var webView: WebView
    private lateinit var statusText: TextView
    private lateinit var memberListContainer: LinearLayout

    private val tracks = LinkedHashMap<String, MutableList<Pair<Double, Double>>>() // GCJ 坐标轨迹
    private var currentPoints: List<MapPoint> = emptyList()
    private var trackVisible = true
    private var refreshing = false
    private var lastRefreshMs = 0L

    private fun dp(v: Int): Int = AppleStyle.dp(this, v)

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun smallBtn(label: String, style: AppleStyle.BtnStyle, onClick: () -> Unit): Button {
        val b = AppleStyle.makeButton(this, label, style, onClick)
        b.minWidth = 0
        b.minimumWidth = 0
        b.minHeight = dp(36)
        b.minimumHeight = dp(36)
        b.textSize = 13f
        b.setPadding(dp(10), dp(6), dp(10), dp(6))
        return b
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = FamilyStore.get(this)
        if (LockPolicyRules.shouldRedirectActivity(store.isLocked, isLockActivity = false)) {
            LockController.launchLockScreen(this)
            finish()
            return
        }
        engine = FamilyEngine.get(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppleStyle.BG_GROUPED)
        }

        // 顶部标题栏
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(AppleStyle.CARD_BG)
            setPadding(dp(6), dp(4), dp(10), dp(4))
        }
        topBar.addView(TextView(this).apply {
            text = "← 返回"
            textSize = 16f
            setTextColor(AppleStyle.BLUE_TEXT)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { finish() }
        })
        topBar.addView(TextView(this).apply {
            text = "全家实时位置地图"
            textSize = 17f
            typeface = AppleStyle.MEDIUM_TYPEFACE
            setTextColor(AppleStyle.LABEL)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(smallBtn("Key 设置", AppleStyle.BtnStyle.TINTED_BLUE) { showKeyDialog() })
        root.addView(topBar)

        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 地图区域：固定 460dp 高度
        val mapFrame = FrameLayout(this).apply {
            background = AppleStyle.roundRect(this@FamilyMapActivity, AppleStyle.CARD_BG, 14f)
        }
        webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                renderMap()
            }
        }
        webView.addJavascriptInterface(MapBridge(), "AndroidMapBridge")
        mapFrame.addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(mapFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(460)).apply {
            setMargins(dp(12), dp(10), dp(12), dp(6))
        })

        // 地图下方操作按钮
        val btnFlow = AppleFlowLayout(this)
        btnFlow.addView(AppleStyle.makeButton(this, "一键刷新全家位置", AppleStyle.BtnStyle.PRIMARY) { refreshAll(true) })
        val trackToggleBtn = AppleStyle.makeButton(this, if (trackVisible) "隐藏轨迹" else "显示轨迹", AppleStyle.BtnStyle.TINTED_BLUE) {}
        trackToggleBtn.setOnClickListener {
            trackVisible = !trackVisible
            trackToggleBtn.text = if (trackVisible) "隐藏轨迹" else "显示轨迹"
            pushTracksToWeb()
            toast(if (trackVisible) "已显示运动轨迹" else "已隐藏运动轨迹")
        }
        btnFlow.addView(trackToggleBtn)
        btnFlow.addView(AppleStyle.makeButton(this, "持续追踪列表", AppleStyle.BtnStyle.NEUTRAL) { showTrackListDialog() })
        content.addView(btnFlow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), dp(4), dp(16), dp(4))
        })

        statusText = TextView(this).apply {
            textSize = 13f
            setTextColor(AppleStyle.LABEL_SECONDARY)
            setPadding(dp(16), dp(4), dp(16), dp(4))
        }
        content.addView(statusText)

        memberListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(memberListContainer)
        val bottomPad = TextView(this).apply { height = dp(20) }
        content.addView(bottomPad)

        setContentView(root)
        loadMapHtml()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (LockPolicyRules.shouldRedirectActivity(FamilyStore.get(this).isLocked, isLockActivity = false)) {
            LockController.launchLockScreen(this)
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::store.isInitialized || LockPolicyRules.shouldRedirectActivity(FamilyStore.get(this).isLocked, isLockActivity = false)) {
            LockController.launchLockScreen(this)
            finish()
            return
        }
        // 进入/回到前台自动拉一次位置，5 秒内节流避免重入
        if (System.currentTimeMillis() - lastRefreshMs >= 5000L) {
            refreshAll(true)
        }
    }

    inner class MapBridge {
        // JS 桥回调在 WebView 私有线程，切回主线程弹窗
        @JavascriptInterface
        fun onPointClick(id: String) {
            runOnUiThread { showPointOpsDialog(id) }
        }
    }

    private fun loadMapHtml() {
        try {
            val raw = assets.open("family_map.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            var html = raw
            val key = store.getSetting("map_js_key", "").trim()
            val sec = store.getSetting("map_js_security_code", "").trim()
            // 仅当用户填写后才替换占位符，未配置时页面走离线 Canvas 兜底
            if (key.isNotEmpty()) html = html.replace("__PLEASE_FILL_MAP_JS_KEY__", key)
            if (sec.isNotEmpty()) html = html.replace("__PLEASE_FILL_SECURITY_CODE__", sec)
            webView.loadDataWithBaseURL("https://localhost/", html, "text/html", "utf-8", null)
        } catch (e: Exception) {
            toast("地图资源加载失败：${e.message ?: "未知错误"}")
        }
    }

    /** 读取本机最近定位缓存（WGS-84），返回 Triple(lat, lon, acc)。 */
    private fun localFix(): Triple<Double, Double, Double>? {
        try {
            val js = EvidenceHub.get(this).lastCachedLocationJson(this)
            if (js != null) {
                val o = JSONObject(js)
                if (o.has("lat") && o.has("lon")) {
                    val la = o.optDouble("lat", 0.0)
                    val lo = o.optDouble("lon", 0.0)
                    if (!(la == 0.0 && lo == 0.0)) return Triple(la, lo, o.optDouble("accuracy", 0.0))
                }
            }
        } catch (_: Exception) {}
        val me = store.liveInfo[store.myMemberId()]
        if (me?.lat != null && me.lon != null && !(me.lat == 0.0 && me.lon == 0.0)) {
            return Triple(me.lat!!, me.lon!!, me.accuracy ?: 0.0)
        }
        return null
    }

    private fun refreshAll(requestRemoteLocate: Boolean) {
        if (refreshing) {
            if (requestRemoteLocate) toast("正在刷新全家位置，请稍候…")
            return
        }
        refreshing = true
        lastRefreshMs = System.currentTimeMillis()
        statusText.text = if (requestRemoteLocate) "正在向在线家人发送静默定位请求并同步位置…" else "正在同步全家位置…"
        scope.launch {
            withContext(Dispatchers.IO) {
                try { engine.runSyncRound() } catch (_: Exception) {}
                if (requestRemoteLocate) {
                    val now = System.currentTimeMillis()
                    val targets = store.liveInfo.values
                        .filter { it.memberId != store.myMemberId() && now - it.lastSeenMs < 90_000L }
                        .map { it.memberId }
                    for (mid in targets) {
                        try { engine.sendCommand(mid, "locate_only", emptyMap(), ttlSec = 600L) } catch (_: Exception) {}
                    }
                    if (targets.isNotEmpty()) delay(4000L)
                }
                try { engine.runSyncRound() } catch (_: Exception) {}
            }
            refreshing = false
            if (!isFinishing && !isDestroyed) renderMap()
        }
    }

    private fun tracksJson(): String {
        val obj = JSONObject()
        for ((mid, list) in tracks) {
            if (list.isEmpty()) continue
            val arr = JSONArray()
            for ((la, lo) in list) arr.put(JSONArray().put(la).put(lo))
            obj.put(mid, arr)
        }
        return obj.toString()
    }

    private fun pushTracksToWeb() {
        try {
            webView.evaluateJavascript("window.setTrackVisible($trackVisible);window.renderTracks(${JSONObject.quote(tracksJson())});", null)
        } catch (_: Exception) {}
    }

    private fun renderMap() {
        val now = System.currentTimeMillis()
        val fix = localFix()
        val batt = try { com.neubofy.veto.utils.Utils.getBatteryLevel(this) } catch (_: Exception) { -1 }
        val points = FamilyMapModel.buildPoints(
            liveMap = store.liveInfo,
            localId = store.myMemberId(),
            localName = store.deviceName(),
            localLat = fix?.first,
            localLon = fix?.second,
            localAcc = fix?.third,
            localBattery = batt,
            nowMs = now
        )
        currentPoints = points

        // 轨迹只在移动超过 15 米时追点，避免静止时 GPS 漂移堆积
        for (p in points) {
            val list = tracks.getOrPut(p.id) { mutableListOf() }
            val last = list.lastOrNull()
            if (last == null || CoordConvert.distanceMeters(last.first, last.second, p.gcjLat, p.gcjLon) > 15.0) {
                list.add(Pair(p.gcjLat, p.gcjLon))
                while (list.size > 80) list.removeAt(0)
            }
        }

        try {
            val pj = FamilyMapModel.toJson(points)
            webView.evaluateJavascript("window.renderFamilyPoints(${JSONObject.quote(pj)});", null)
            pushTracksToWeb()
        } catch (_: Exception) {}

        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(now))
        statusText.text = "地图已定位 ${points.size} 台设备 · 本机坐标" + (if (fix != null) "正常" else "暂缺") + " · 刷新于 $timeStr"
        renderMemberCards(points, now, fix)
    }

    private fun formatDistance(m: Double): String =
        if (m < 1000.0) "${m.toInt()} 米" else String.format(Locale.getDefault(), "%.2f 公里", m / 1000.0)

    private fun formatAgo(lastSeenMs: Long, now: Long): String {
        if (lastSeenMs <= 0L) return "未知"
        val diff = (now - lastSeenMs).coerceAtLeast(0L)
        return when {
            diff < 10_000L -> "刚刚"
            diff < 60_000L -> "${diff / 1000} 秒前"
            diff < 3_600_000L -> "${diff / 60_000} 分钟前"
            else -> "${diff / 3_600_000} 小时前"
        }
    }

    private fun renderMemberCards(points: List<MapPoint>, now: Long, localFix: Triple<Double, Double, Double>?) {
        memberListContainer.removeAllViews()
        if (points.isEmpty()) {
            val card = AppleStyle.makeCard(this)
            card.addView(TextView(this).apply {
                text = "暂未获取到任何位置坐标。\n可点击上方「一键刷新全家位置」，或点成员「定位」唤醒对方上报。"
                textSize = 14f
                setTextColor(AppleStyle.LABEL_SECONDARY)
            })
            memberListContainer.addView(card)
            return
        }
        val trackingSet = trackingIds()
        for (p in points) {
            val card = AppleStyle.makeCard(this, bottomMarginDp = 10)

            val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            header.addView(TextView(this).apply {
                text = (if (p.isLocal) "📍 ${p.name}（我）" else "📍 ${p.name}") + (if (p.locked) "  🔒已锁" else "")
                textSize = 15f
                typeface = AppleStyle.MEDIUM_TYPEFACE
                setTextColor(AppleStyle.LABEL)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val statusBadge = if (p.isOnline) "在线" else "离线"
            header.addView(
                AppleStyle.makeBadge(
                    this,
                    statusBadge,
                    if (p.isOnline) AppleStyle.TINT_GREEN_BG else AppleStyle.CONTROL_GRAY,
                    if (p.isOnline) AppleStyle.GREEN_TEXT else AppleStyle.LABEL_SECONDARY
                )
            )
            card.addView(header)

            val battStr = if (p.battery >= 0) "电量 ${p.battery}%" else "电量未知"
            val distStr = if (localFix != null && !p.isLocal) {
                " · 距离我 " + formatDistance(CoordConvert.distanceMeters(localFix.first, localFix.second, p.wgsLat, p.wgsLon))
            } else ""
            card.addView(TextView(this).apply {
                text = "$battStr$distStr · 更新于 ${if (p.isLocal) "刚刚" else formatAgo(p.lastSeenMs, now)}"
                textSize = 13f
                setTextColor(AppleStyle.LABEL_SECONDARY)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })

            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val bLoc = smallBtn("定位", AppleStyle.BtnStyle.TINTED_BLUE) { locateSingle(p) }
            val isTracking = trackingSet.contains(p.id)
            val bTrack = smallBtn(
                if (isTracking) "追踪中…" else "追踪",
                if (isTracking) AppleStyle.BtnStyle.TINTED_ORANGE else AppleStyle.BtnStyle.TINTED_GREEN
            ) {
                if (isTracking) showTrackingActionDialog(p) else showTrackConfigDialog(p)
            }
            // 按产品要求：挂失锁机直接下发 lock，不加二次确认
            val bLock = smallBtn("挂失锁机", AppleStyle.BtnStyle.TINTED_RED) {
                sendCommandIo(p.id, "lock", emptyMap(), "已向 ${p.name} 下发挂失锁机")
            }
            row.addView(bLoc, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6); topMargin = dp(10) })
            row.addView(bTrack, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(3); rightMargin = dp(3); topMargin = dp(10) })
            row.addView(bLock, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6); topMargin = dp(10) })
            card.addView(row)
            memberListContainer.addView(card)
        }
    }

    private fun locateSingle(p: MapPoint) {
        if (p.isLocal) {
            toast("这是本机，正在刷新本地位置…")
            refreshAll(false)
            return
        }
        sendCommandIo(p.id, "locate_only", emptyMap(), "已向 ${p.name} 发送静默定位")
        scope.launch {
            delay(3000L)
            refreshAll(false)
        }
    }

    private fun showPointOpsDialog(id: String) {
        val p = currentPoints.firstOrNull { it.id == id }
        if (p == null) {
            toast("未找到该设备的位置详情")
            return
        }
        val tracking = trackingIds().contains(p.id)
        val items = arrayOf("立即定位（静默不拍照）", if (tracking) "停止持续追踪" else "开启持续追踪", "挂失锁机（立即锁屏）")
        val d = AppleStyle.appleDialogBuilder(this)
            .setTitle(p.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> locateSingle(p)
                    1 -> if (tracking) stopTracking(p) else showTrackConfigDialog(p)
                    2 -> sendCommandIo(p.id, "lock", emptyMap(), "已向 ${p.name} 下发挂失锁机")
                }
            }
            .setNegativeButton("取消", null)
            .create()
        d.show()
        AppleStyle.styleDialog(d)
    }

    private fun trackingIds(): MutableSet<String> =
        store.getSetting("tracking_peers", "")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableSet()

    private fun setTracking(id: String, active: Boolean) {
        val s = trackingIds()
        if (active) s.add(id) else s.remove(id)
        store.putSetting("tracking_peers", s.joinToString(","))
    }

    private fun showTrackingActionDialog(p: MapPoint) {
        val d = AppleStyle.appleDialogBuilder(this)
            .setTitle("${p.name} 正在持续追踪")
            .setItems(arrayOf("停止追踪", "重新设置追踪参数")) { _, which ->
                if (which == 0) stopTracking(p) else showTrackConfigDialog(p)
            }
            .setNegativeButton("取消", null)
            .create()
        d.show()
        AppleStyle.styleDialog(d)
    }

    private fun stopTracking(p: MapPoint) {
        sendCommandIo(p.id, "track_stop", emptyMap(), "已通知 ${p.name} 停止追踪")
        setTracking(p.id, false)
        renderMap()
    }

    private fun showTrackListDialog() {
        val ids = trackingIds().toList()
        if (ids.isEmpty()) {
            val d = AppleStyle.appleDialogBuilder(this)
                .setTitle("持续追踪列表")
                .setMessage("当前没有正在持续追踪的设备。\n在下方成员卡片点击「追踪」即可开启定时上报轨迹与拍照。")
                .setPositiveButton("知道了", null)
                .create()
            d.show()
            AppleStyle.styleDialog(d)
            return
        }
        val names = ids.map { id ->
            currentPoints.firstOrNull { it.id == id }?.name
                ?: store.liveInfo[id]?.deviceName?.ifBlank { null }
                ?: id.take(8)
        }
        val d = AppleStyle.appleDialogBuilder(this)
            .setTitle("正在追踪 ${ids.size} 台设备")
            .setItems(names.toTypedArray()) { _, which ->
                val targetId = ids[which]
                sendCommandIo(targetId, "track_stop", emptyMap(), "已停止对 ${names[which]} 的追踪")
                setTracking(targetId, false)
                renderMap()
            }
            .setNegativeButton("关闭", null)
            .create()
        d.show()
        AppleStyle.styleDialog(d)
    }

    private fun addRadioGroup(parent: LinearLayout, title: String, options: List<String>): RadioGroup {
        val tv = TextView(this).apply {
            text = title
            textSize = 14f
            typeface = AppleStyle.MEDIUM_TYPEFACE
            setTextColor(AppleStyle.LABEL)
        }
        parent.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        val rg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        options.forEachIndexed { i, opt ->
            val rb = RadioButton(this).apply {
                text = opt
                textSize = 13f
                setTextColor(AppleStyle.LABEL)
                id = ViewGroup.generateViewId()
            }
            rg.addView(rb, RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (i == 0) rg.check(rb.id)
        }
        parent.addView(rg)
        return rg
    }

    private fun showTrackConfigDialog(p: MapPoint) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), dp(4)) }
        val rgInterval = addRadioGroup(box, "追踪间隔", listOf("30秒", "60秒", "3分钟"))
        val rgPhoto = addRadioGroup(box, "是否拍照", listOf("不带拍照", "每3分钟拍一张", "每次都拍"))
        val rgDur = addRadioGroup(box, "持续时长", listOf("30分钟", "2小时", "8小时"))

        val d = AppleStyle.appleDialogBuilder(this)
            .setTitle("持续追踪 ${p.name}")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("开始追踪", null)
            .setNegativeButton("取消", null)
            .create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val intervalSec = when (rgInterval.checkedRadioButtonId) {
                    rgInterval.getChildAt(1).id -> "60"
                    rgInterval.getChildAt(2).id -> "180"
                    else -> "30"
                }
                val photoIdx = when (rgPhoto.checkedRadioButtonId) {
                    rgPhoto.getChildAt(1).id -> 1
                    rgPhoto.getChildAt(2).id -> 2
                    else -> 0
                }
                val durMin = when (rgDur.checkedRadioButtonId) {
                    rgDur.getChildAt(1).id -> "120"
                    rgDur.getChildAt(2).id -> "480"
                    else -> "30"
                }
                val params = mutableMapOf(
                    "intervalSec" to intervalSec,
                    "withPhoto" to (if (photoIdx == 0) "0" else "1"),
                    "durationMin" to durMin
                )
                if (photoIdx == 1) params["photoEverySec"] = "180"
                d.dismiss()
                sendCommandIo(p.id, "track_start", params, "已向 ${p.name} 下发持续追踪指令") {
                    setTracking(p.id, true)
                    renderMap()
                }
            }
        }
        d.show()
        AppleStyle.styleDialog(d)
    }

    private fun showKeyDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), dp(4)) }
        box.addView(TextView(this).apply {
            text = "在高德开放平台申请「Web端(JS API)」类型的 Key，需同时填写对应安全密钥。保存后会自动同步给在线家人。"
            textSize = 13f
            setTextColor(AppleStyle.LABEL_SECONDARY)
        })
        val keyInput: EditText = AppleStyle.makeInput(this, "高德 Web端 JS API Key", store.getSetting("map_js_key", ""))
        val secInput: EditText = AppleStyle.makeInput(this, "安全密钥 securityJsCode", store.getSetting("map_js_security_code", ""))
        box.addView(keyInput)
        box.addView(secInput)

        val d = AppleStyle.appleDialogBuilder(this)
            .setTitle("地图 Key 设置")
            .setView(box)
            .setPositiveButton("保存并同步", null)
            .setNegativeButton("取消", null)
            .create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val key = keyInput.text.toString().trim()
                val sec = secInput.text.toString().trim()
                store.putSetting("map_js_key", key)
                store.putSetting("map_js_security_code", sec)
                d.dismiss()
                loadMapHtml()
                syncMapKeyToPeers(key, sec)
            }
        }
        d.show()
        AppleStyle.styleDialog(d)
    }

    private fun syncMapKeyToPeers(key: String, sec: String) {
        toast("Key 已保存，正在同步给在线家人…")
        scope.launch {
            val (sent, total) = withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                val targets = store.liveInfo.values
                    .filter { it.memberId != store.myMemberId() && now - it.lastSeenMs < 90_000L }
                    .map { it.memberId }
                var okCount = 0
                for (mid in targets) {
                    try {
                        val r = engine.sendCommand(mid, "map_cfg", mapOf("mapKey" to key, "secCode" to sec), ttlSec = 3600L)
                        if (r.first) okCount++
                    } catch (_: Exception) {}
                }
                Pair(okCount, targets.size)
            }
            toast(if (total == 0) "Key 已保存（当前无在线家人需同步）" else "Key 已保存并同步给 $sent/$total 台在线家人")
        }
    }

    private fun sendCommandIo(
        targetId: String,
        action: String,
        params: Map<String, String>,
        msg: String,
        onDone: (() -> Unit)? = null
    ) {
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                val res = try {
                    engine.sendCommand(targetId, action, params, ttlSec = 1800L)
                } catch (e: Exception) {
                    Pair(false, e.message ?: "网络异常")
                }
                try { store.audit("map_$action", msg, targetId, store.deviceName()) } catch (_: Exception) {}
                res
            }
            toast(if (r.first) "$msg（已送达）" else "$msg（对方暂离线，已加入待发队列）")
            onDone?.invoke()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
        try {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
