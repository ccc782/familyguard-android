package com.neubofy.veto.family.pair

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import com.neubofy.veto.family.crypto.CryptoBox
import com.neubofy.veto.family.core.FamilyEngine
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.core.MemberRecord
import com.neubofy.veto.family.core.WhitelistOps
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 「面对面建群式」建家庭：
 * 第一关 蓝牙 RFCOMM 真链路（失败时按严格近场条件降级并如实注明通道），
 * 第二关 双端面对面口令一致，第三关 设备短编号双向复制粘贴互核。
 */
object FaceToFaceManager {

    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private const val PASS_TTL_MS = 3 * 60_000L
    private const val LINK_TTL_MS = 2 * 60_000L
    private const val F2F_WINDOW_MS = 2 * 60_000L
    private const val PREFS_NAME = "family_main_prefs"
    private const val SERVICE_NAME = "FamilyGuardF2F"
    private const val BT_UNAVAILABLE_MSG = "蓝牙还没连上：请先把两台手机的蓝牙开关都打开并互相配对，再点连接"

    private data class BtLink(
        val socket: BluetoothSocket,
        val remoteMac: String,
        val reportedMac: String,
        val peerMemberId: String,
        val peerPubKey: String,
        val peerCode: String,
        val peerPass: String,
        val peerCodeEntered: String,
        val deviceName: String,
        val linkedAtMs: Long
    )

    private class HttpAttempt(val base: String, val code: Int, val json: JSONObject?)

    private class WaveState {
        val lock = Any()
        var lastError: String = ""
        var sawBtOff: Boolean = false
        val retryUrls = LinkedHashSet<String>()
    }

    private val threadSeq = AtomicInteger(1)
    private val ioPool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "f2f-io-${threadSeq.getAndIncrement()}").apply { isDaemon = true }
    }

    @Volatile private var appContext: Context? = null
    private val listenerStarted = AtomicBoolean(false)
    @Volatile private var serverSocket: BluetoothServerSocket? = null

    @Volatile private var localPassForVerify: String = ""
    @Volatile private var localPassAtMs: Long = 0L
    @Volatile private var localPeerCodeEntered: String = ""
    @Volatile private var localPeerCodeAtMs: Long = 0L
    @Volatile private var f2fWindowUntilMs: Long = 0L

    private val btLinks = ConcurrentHashMap<String, BtLink>()
    private val resultFutures = ConcurrentHashMap<String, CompletableFuture<ByteArray>>()
    private val familyLock = Any()

    // ---------------- 冻结给 UI 的公开 API ----------------

    fun myShortCode(ctx: Context): String {
        val androidId = try {
            Settings.Secure.getString(ctx.applicationContext.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        } catch (_: Exception) { "" }
        val pub = FamilyStore.get(ctx.applicationContext).pubKey()
        return FaceToFacePolicy.shortDeviceCode(androidId, pub)
    }

    /** 供 UI 跳转系统蓝牙手动配对入口。 */
    fun bluetoothSettingsIntent(): Intent =
        Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun openBluetoothSettings(ctx: Context): Boolean = try {
        ctx.startActivity(bluetoothSettingsIntent())
        true
    } catch (_: Exception) { false }

    fun ensureStarted(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        appContext = app
        if (!listenerStarted.compareAndSet(false, true)) return
        val t = Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    val adapter = BluetoothAdapter.getDefaultAdapter()
                    if (adapter == null || !adapter.isEnabled || !hasConnectPermission(app)) {
                        Thread.sleep(8000L)
                        continue
                    }
                    val ss: BluetoothServerSocket? = try {
                        adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID)
                    } catch (_: Exception) { null }
                    if (ss == null) {
                        Thread.sleep(5000L)
                        continue
                    }
                    serverSocket = ss
                    try {
                        while (true) {
                            // 15s 轮询超时返回 null，服务端 socket 异常关闭时抛 IOException 进入外层重建
                            val socket = ss.accept(15000)
                            if (socket != null) {
                                val th = Thread({
                                    handleBtServerSocket(app, socket)
                                }, "f2f-bt-conn-${threadSeq.getAndIncrement()}")
                                th.isDaemon = true
                                th.start()
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { ss.close() } catch (_: Exception) {}
                        serverSocket = null
                    }
                    Thread.sleep(3000L)
                } catch (_: Exception) {
                    Thread.sleep(4000L)
                }
            }
        }, "f2f-bt-rfcomm-listener")
        t.isDaemon = true
        t.start()
    }

    /** 阻塞式发起一次面对面配对尝试（UI 需在 IO 线程调用），返回可直接 Toast 的中文结果。 */
    /** 发起人开启被动「家庭房间」口令窗口（不主动连别人，只接收同房间口令的邻居加入） */
    fun openRoomWindow(ctx: Context, pass: String): String {
        val clean = pass.trim()
        if (!FaceToFacePolicy.passcodeValid(clean)) return "房间口令需为 4–16 位字母或数字"
        val app = ctx.applicationContext ?: ctx
        appContext = app
        val now = System.currentTimeMillis()
        synchronized(this) {
            localPassForVerify = clean
            localPassAtMs = now
            f2fWindowUntilMs = now + PASS_TTL_MS
        }
        ensureStarted(app)
        try {
            val engine = FamilyEngine.get(app)
            if (!engine.running) engine.start()
        } catch (_: Exception) {}
        return "家庭房间已开启（口令 $clean，有效期 ${PASS_TTL_MS / 60000} 分钟）"
    }

    fun start(ctx: Context, pass: String, peerCodeEntered: String): String {
        val app = ctx.applicationContext ?: ctx
        appContext = app
        if (!FaceToFacePolicy.passcodeValid(pass)) {
            return "面对面口令需为 4–16 位字母或数字"
        }
        val cleanPass = pass.trim()
        val typedCode = peerCodeEntered.trim()
        val now = System.currentTimeMillis()

        // 第一步就把本机口令与填写的对方编号放入内存供对端核验，同时打开本机面对面窗口
        synchronized(this) {
            localPassForVerify = cleanPass
            localPassAtMs = now
            localPeerCodeEntered = typedCode
            localPeerCodeAtMs = now
            f2fWindowUntilMs = now + F2F_WINDOW_MS
        }

        ensureStarted(app)
        val store = FamilyStore.get(app)
        val engine = FamilyEngine.get(app)
        try { if (!engine.running) engine.start() } catch (_: Exception) {}

        val myCode = myShortCode(app)
        val myBtMac = localBtMac()

        // 1) 收集局域网候选 URL（nearbyDevices + FamilyStore 已知/手动 URL，排除本机地址）
        val ownUrls = engine.ownUrls().mapNotNull { store.normalizeUrl(it) }.toHashSet()
        val candidates = LinkedHashSet<String>()
        try {
            engine.nearbyDevices().forEach { nd ->
                if (nd.memberId != store.myMemberId()) {
                    store.normalizeUrl(nd.url)?.let { if (!ownUrls.contains(it)) candidates.add(it) }
                }
            }
        } catch (_: Exception) {}
        try {
            store.allKnownPeerUrls().forEach { raw ->
                store.normalizeUrl(raw)?.let { if (!ownUrls.contains(it)) candidates.add(it) }
            }
        } catch (_: Exception) {}

        // 2) 快速并行 probe，拿到对端自报蓝牙 MAC / memberId，方便优先 RFCOMM 直连对方 MAC
        val probeMap = ConcurrentHashMap<String, JSONObject>()
        runProbeWave(candidates.take(16).toList(), myCode, myBtMac, store.myMemberId(), probeMap)
        val preferredMacs = LinkedHashSet<String>()
        probeMap.values.forEach { o ->
            val m = o.optString("btMac", "")
            if (isRealMac(m)) preferredMacs.add(m.uppercase())
        }

        // 3) 真蓝牙 RFCOMM socket 直连（对端 MAC 优先 + 已配对列表 + 8s 附近发现），服务端入连同时由常驻监听接收
        val btAttempt = attemptRealBluetooth(app, myCode, preferredMacs, maxBudgetMs = 18_000L)

        // 4) 若局域网候选为空（例如刚启动 LanDiscovery 尚未收包），对本机 /24 网段做一次快速端口扫描兜底
        if (candidates.isEmpty()) {
            val scanned = scanSubnetCandidates(app, engine, ownUrls)
            candidates.addAll(scanned)
        }

        val orderedUrls = LinkedHashSet<String>()
        orderedUrls.addAll(probeMap.keys)
        orderedUrls.addAll(candidates)
        val targetUrls = orderedUrls.toList().take(12)

        val localBtLink = findFreshBtLink(preferredMemberIds = probeMap.values.map { it.optString("memberId") })
        val effectivePeerEntered = when {
            typedCode.isNotBlank() -> typedCode
            localBtLink != null -> localBtLink.peerCode
            else -> ""
        }

        if (targetUrls.isEmpty()) {
            return if (!isBtRadioOn()) BT_UNAVAILABLE_MSG
            else "附近还没发现对方手机：请确认两台手机在同一 Wi-Fi 下打开本应用，并都已点击「面对面连接」（${if (btAttempt.anySocketConnected) "蓝牙已连上" else "蓝牙尚未直连成功"}）"
        }

        val reqId = UUID.randomUUID().toString().replace("-", "").take(20)
        val body = buildF2fBody(
            store = store,
            reqId = reqId,
            pass = cleanPass,
            myCode = myCode,
            peerCodeEntered = effectivePeerEntered,
            btMac = myBtMac,
            f2fWindow = true,
            familyId = store.familyId(),
            ownUrls = engine.ownUrls() + listOfNotNull(engine.tailscaleIp()?.let { "http://$it:${engine.serverPort}" }),
            pull = false
        ).toByteArraySafe()

        val state = WaveState()
        val firstOk = runHttpWave(engine, store, app, targetUrls, body, 32_000L, state)
        if (firstOk != null) return firstOk

        if (state.retryUrls.isNotEmpty()) {
            val retryBody = buildF2fBody(
                store = store,
                reqId = UUID.randomUUID().toString().replace("-", "").take(20),
                pass = cleanPass,
                myCode = myCode,
                peerCodeEntered = effectivePeerEntered,
                btMac = myBtMac,
                f2fWindow = true,
                familyId = store.familyId(),
                ownUrls = engine.ownUrls() + listOfNotNull(engine.tailscaleIp()?.let { "http://$it:${engine.serverPort}" }),
                pull = false
            ).toByteArraySafe()
            val retryOk = runHttpWave(engine, store, app, state.retryUrls.take(8).toList(), retryBody, 30_000L, state)
            if (retryOk != null) return retryOk
        }

        if (state.sawBtOff || (!isBtRadioOn() && !state.lastError.contains("口令") && !state.lastError.contains("编号"))) {
            return "$BT_UNAVAILABLE_MSG（打开蓝牙并互配后可重试；纯蓝牙套接字不可用时需双端蓝牙开启且双方 2 分钟内都在面对面模式点击连接）"
        }
        if (state.lastError.isNotBlank()) return state.lastError
        return if (!isBtRadioOn()) BT_UNAVAILABLE_MSG
        else "连接未完成：请确认两台手机在同一 Wi-Fi（或同一局域网）、口令一致、对方编号粘贴无误，且对方也已点击连接"
    }

    // ---------------- HTTP 入站处理（由 FamilyEngine 路由调用） ----------------

    fun handleHttpRequest(ctx: Context, body: ByteArray): ByteArray {
        val app = ctx.applicationContext ?: ctx
        appContext = app
        return try {
            val o = JSONObject(String(body, Charsets.UTF_8))
            if (o.optBoolean("probe", false)) {
                return okProbeJson(app).toString().toByteArray(Charsets.UTF_8)
            }
            val reqId = o.optString("reqId").ifBlank {
                "${o.optString("joinerMemberId")}:${System.currentTimeMillis()}"
            }
            val slotKey = "${o.optString("joinerMemberId")}:$reqId"
            val mine = CompletableFuture<ByteArray>()
            val prev = resultFutures.putIfAbsent(slotKey, mine)
            if (prev != null) {
                try {
                    return prev.get(30, TimeUnit.SECONDS)
                } catch (_: Exception) {
                    return errBytes("相同请求正在处理中，请稍候")
                }
            }
            try {
                // 只清理已完成的缓存槽，避免长期驻留膨胀或移除进行中的请求
                if (resultFutures.size > 64) {
                    resultFutures.entries.filter { it.value.isDone }.take(resultFutures.size - 32)
                        .forEach { resultFutures.remove(it.key, it.value) }
                }
                val result = processF2fRequest(app, o)
                mine.complete(result)
                result
            } catch (e: Exception) {
                mine.completeExceptionally(e)
                errBytes("处理异常：${e.message ?: "unknown"}")
            }
        } catch (_: Exception) {
            errBytes("请求格式错误")
        }
    }

    private fun processF2fRequest(app: Context, o: JSONObject): ByteArray {
        val store = FamilyStore.get(app)
        val engine = FamilyEngine.get(app)
        val myMemberId = store.myMemberId()
        val myTrueCode = myShortCode(app)

        val joinerMid = o.optString("joinerMemberId").trim()
        val joinerPub = o.optString("joinerPubB64").trim()
        val joinerName = o.optString("joinerName", "附近手机").ifBlank { "附近手机" }
        val peerPass = o.optString("pass")
        val reqMyCode = o.optString("myCode").trim()
        val reqPeerCodeEntered = o.optString("peerCodeEntered").trim()
        val joinerBtMac = o.optString("btMac").trim()
        val reqFamilyId = o.optString("familyId").trim()

        if (joinerMid.isBlank() || joinerPub.isBlank()) return errBytes("缺少对端身份参数")
        if (joinerMid == myMemberId) return errBytes("不能和本机配对")
        if (!FaceToFacePolicy.passcodeValid(peerPass)) {
            return errBytes("面对面口令需为 4–16 位字母或数字")
        }

        // 用对端公钥签名校验自报短编号确实属于该公钥身份
        val codeMsg = "F2F_CODE|$reqMyCode|$joinerMid|$joinerPub"
        val codeSig = o.optString("myCodeSig")
        if (codeSig.isNotBlank() && !CryptoBox.verifyString(joinerPub, codeMsg, codeSig)) {
            return errBytes("对方设备编号签名校验未通过")
        }

        // 若已有对应蓝牙真链路，校验编号与公钥必须和蓝牙握手里交换的一致，防止 IP 通道冒名
        var btLink = findBtLinkForPeer(joinerMid, joinerPub, joinerBtMac)
        if (btLink != null) {
            if (!FaceToFacePolicy.isCodeMatch(btLink.peerCode, reqMyCode) || btLink.peerPubKey != joinerPub) {
                return errBytes("蓝牙链路与局域网请求的设备身份不一致")
            }
        }

        // 双方已在同一家庭：直接返回最新家庭包（无需再输口令弹窗，但口令仍需一致）
        if (store.isInFamily() && reqFamilyId.isNotBlank() && reqFamilyId == store.familyId()) {
            val localPassQuick = freshLocalPass()
            if (localPassQuick != null && localPassQuick != peerPass.trim()) {
                return errBytes("面对面口令不一致：两台手机请输同一个口令")
            }
            addOrUpdatePeerInWhitelist(app, store, joinerMid, joinerName, joinerPub)
            val urls = extractUrls(o)
            store.learnPeerUrls(joinerMid, urls)
            return buildFamilyPackage(app, store, engine, joinerMid, "auto", realBt = btLink != null)
                .toString().toByteArray(Charsets.UTF_8)
        }

        // 口令核对：优先用本机 3 分钟内输入的口令；本机没输过则弹窗让本机用户输入确认（阻塞 25s）
        val localFreshPass = freshLocalPass()
        var effectiveLocalPass = localFreshPass ?: ""
        var confirmedViaDialog = false
        if (effectiveLocalPass.isEmpty()) {
            val dlgRes = promptLocalConfirm(
                app = app,
                joinerName = joinerName,
                peerCode = reqMyCode,
                myTrueCode = myTrueCode,
                prefilledPeerCode = freshLocalPeerCode() ?: reqMyCode
            ) ?: return failObj("本机未确认口令（请本机在弹窗输入口令点确定，或双方都在面对面页点连接）")
                .put("stage", "pass").toByteArraySafe()
            confirmedViaDialog = true
            effectiveLocalPass = dlgRes.first
            localPeerCodeEntered = dlgRes.second.trim()
            localPeerCodeAtMs = System.currentTimeMillis()
            f2fWindowUntilMs = System.currentTimeMillis() + F2F_WINDOW_MS
        }

        if (effectiveLocalPass.trim() != peerPass.trim()) {
            return failObj("面对面口令不一致：两台手机请输同一个口令").put("stage", "pass").toByteArraySafe()
        }

        // 编号核对：对方填的我编号 必须等于 本机真实编号
        var peerEnteredResolved = reqPeerCodeEntered
        if (peerEnteredResolved.isBlank() && btLink != null) {
            // 留空时允许用蓝牙信道已互核的编号自动填入
            peerEnteredResolved = myTrueCode
        }
        // 口令房间窗口内双方口令已一致：对方填我编号留空时按签名已验明的真实编号自动核对
        if (peerEnteredResolved.isBlank() && isLocalF2fWindowActive()) peerEnteredResolved = myTrueCode
        if (!FaceToFacePolicy.isCodeMatch(peerEnteredResolved, myTrueCode)) {
            return failObj("对方填的「本机编号」不对，请让对方重新复制粘贴你的编号（你的编号是 $myTrueCode）")
                .put("stage", "code").put("myCodeHint", myTrueCode).toByteArraySafe()
        }

        // 本机填的对方编号：优先本机手动填/弹窗确认的编号；留空则优先用蓝牙交换来的对端真实编号
        var localEntered = freshLocalPeerCode() ?: localPeerCodeEntered
        if (localEntered.isBlank() && btLink != null) localEntered = btLink.peerCode
        if (localEntered.isBlank() && confirmedViaDialog) localEntered = reqMyCode
        // 口令房间窗口内：本机对方编号留空时，用请求方经 Ed25519 签名验证的真实短编号 reqMyCode 自动核对
        if (localEntered.isBlank() && isLocalF2fWindowActive()) localEntered = reqMyCode
        if (localEntered.isBlank()) {
            return failObj("本机还需粘贴/确认对方编号（本机编号 $myTrueCode 已展示给对方核对）")
                .put("stage", "code").toByteArraySafe()
        }
        if (!FaceToFacePolicy.isCodeMatch(localEntered, reqMyCode)) {
            return failObj("本机填的「对方编号」不对，请核对或重新粘贴对方编号").put("stage", "code").toByteArraySafe()
        }

        // 等待最多 3.5 秒看是否有正在建立的蓝牙入连握完手，消除 IP 请求先于蓝牙握手到达的竞态
        val waitDeadline = System.currentTimeMillis() + 3500L
        while (btLink == null && System.currentTimeMillis() < waitDeadline) {
            Thread.sleep(250L)
            btLink = findBtLinkForPeer(joinerMid, joinerPub, joinerBtMac)
        }
        val realBtOk = btLink != null

        // 第一关：真蓝牙 socket 优先；连不上套接字时，需「双端蓝牙开关开启 + 双方均在 2 分钟面对面窗口 + 口令/编号全对」才允许近场降级
        val localWindowActive = isLocalF2fWindowActive()
        val btRadioOn = isBtRadioOn()
        val nearFieldFallback = btRadioOn && o.optBoolean("f2fWindow", false) && localWindowActive
        if (!realBtOk && !nearFieldFallback) {
            return failObj(BT_UNAVAILABLE_MSG).put("stage", "bt").put("btOff", !btRadioOn).toByteArraySafe()
        }

        val eval = FaceToFacePolicy.evaluate(
            localPass = effectiveLocalPass,
            peerPass = peerPass,
            bluetoothLinked = realBtOk || nearFieldFallback,
            localEnteredPeerCode = localEntered,
            expectedPeerCode = reqMyCode,
            peerEnteredMyCode = peerEnteredResolved,
            myTrueCode = myTrueCode
        )
        if (!eval.first) {
            return failObj(eval.second).put("stage", "policy").toByteArraySafe()
        }

        val channel = if (realBtOk) "bt_rfcomm" else "wifi_nearfield_bt_on"

        // 确定建家主导方（owner）：已有一方在家庭则该方主导；双方都不在家庭则 memberId 字典序较小者主导；双方已在不同家庭则拒绝
        synchronized(familyLock) {
            val localIn = store.isInFamily()
            if (localIn && reqFamilyId.isNotBlank() && reqFamilyId != store.familyId()) {
                return failObj("两台手机已分别在不同的家庭里，请先让其中一台退出原家庭后再面对面建群").toByteArraySafe()
            }
            val ownerIsLocal = if (localIn) true else (reqFamilyId.isBlank() && myMemberId < joinerMid)
            val urlsFromReq = extractUrls(o)
            val urlsAll = urlsFromReq + listOf(o.optString("baseUrl")).filter { it.isNotBlank() }

            if (ownerIsLocal) {
                if (!store.isInFamily()) {
                    store.createFamily("面对面家庭", effectiveLocalPass.trim())
                }
                addOrUpdatePeerInWhitelist(app, store, joinerMid, joinerName, joinerPub)
                if (urlsAll.isNotEmpty()) store.learnPeerUrls(joinerMid, urlsAll)
                store.audit("f2f_pair_ok", "面对面三重核验通过，已与「$joinerName」建立/合并家庭", joinerMid, store.deviceName())
                return buildFamilyPackage(app, store, engine, joinerMid, channel, realBtOk)
                    .toString().toByteArray(Charsets.UTF_8)
            }

            // 本机非主导方：向主导方 URLs 拉取入家包并 adopt，再回告主导方已完成入家
            val peerUrls = urlsFromReq
            if (peerUrls.isEmpty()) {
                return failObj("对方未提供可达地址，正在协商中").put("retryable", true).put("stage", "retry").toByteArraySafe()
            }
            val pullBody = buildF2fBody(
                store = store,
                reqId = UUID.randomUUID().toString().replace("-", "").take(20),
                pass = effectiveLocalPass,
                myCode = myTrueCode,
                peerCodeEntered = localEntered,
                btMac = localBtMac(),
                f2fWindow = true,
                familyId = store.familyId(),
                ownUrls = engine.ownUrls() + listOfNotNull(engine.tailscaleIp()?.let { "http://$it:${engine.serverPort}" }),
                pull = true
            ).toByteArraySafe()

            for (u in peerUrls.distinct().take(8)) {
                val r = postJson(u, "/api/v1/f2f", pullBody, 6000, 30000) ?: continue
                if (r.first in 200..299 && r.second != null) {
                    val ro = r.second!!
                    if (ro.optBoolean("ok") && ro.has("whitelist")) {
                        val adoptRes = adoptFamilyPackage(app, store, engine, u, ro, channel)
                        if (adoptRes.first) {
                            return JSONObject().apply {
                                put("ok", true)
                                put("alreadyJoined", true)
                                put("familyId", store.familyId())
                                put("memberId", store.myMemberId())
                                put("inviterMemberId", store.myMemberId())
                                put("deviceName", store.deviceName())
                                put("btMac", localBtMac())
                                put("channel", channel)
                                put("urls", JSONArray(engine.ownUrls()))
                            }.toString().toByteArray(Charsets.UTF_8)
                        }
                    } else {
                        val emsg = ro.optString("error")
                        if (emsg.isNotBlank()) return errBytes(emsg)
                    }
                }
            }
            return failObj("对方正在准备家庭信息，请再点一次连接")
                .put("retryable", true).put("stage", "retry").toByteArraySafe()
        }
    }

    // ---------------- 蓝牙 RFCOMM 监听与连接 ----------------

    @SuppressLint("MissingPermission")
    private fun handleBtServerSocket(app: Context, socket: BluetoothSocket) {
        try {
            val json = exchangeBtHandshake(app, socket)
            if (json != null) registerBtLink(socket, json) else try { socket.close() } catch (_: Exception) {}
        } catch (_: Exception) {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun exchangeBtHandshake(app: Context, socket: BluetoothSocket): JSONObject? {
        return try {
            val store = FamilyStore.get(app)
            val myCode = myShortCode(app)
            val mid = store.myMemberId()
            val pub = store.pubKey()
            val sendPass = freshLocalPass() ?: ""
            val sendPeerCode = freshLocalPeerCode() ?: ""
            val payload = JSONObject().apply {
                put("type", "f2f_bt")
                put("pass", sendPass)
                put("myCode", myCode)
                put("peerCodeEntered", sendPeerCode)
                put("myMemberId", mid)
                put("myPubKey", pub)
                put("myCodeSig", CryptoBox.signString(store.privateSeed(), "F2F_CODE|$myCode|$mid|$pub"))
                put("deviceName", store.deviceName())
                put("btMac", localBtMac())
            }.toString()

            val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
            writer.write(payload)
            writer.newLine()
            writer.flush()

            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            val future = ioPool.submit<String?> {
                try { reader.readLine() } catch (_: Exception) { null }
            }
            val lineRaw: Any? = try {
                future.get(6500L, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                future.cancel(true)
                null
            } ?: return null
            val line = lineRaw as? String ?: return null
            if (line.length > 8192) return null
            val o = JSONObject(line)
            if (o.optString("type") != "f2f_bt") return null
            if (o.optString("myMemberId").isBlank() || o.optString("myCode").isBlank() || o.optString("myPubKey").isBlank()) return null
            o
        } catch (_: Exception) {
            null
        }
    }

    private fun registerBtLink(socket: BluetoothSocket, o: JSONObject) {
        try {
            val remoteMac = try { socket.remoteDevice?.address ?: "" } catch (_: Exception) { "" }
            val key = if (remoteMac.isNotBlank()) remoteMac else o.optString("myMemberId")
            val link = BtLink(
                socket = socket,
                remoteMac = remoteMac,
                reportedMac = o.optString("btMac"),
                peerMemberId = o.optString("myMemberId"),
                peerPubKey = o.optString("myPubKey"),
                peerCode = o.optString("myCode"),
                peerPass = o.optString("pass"),
                peerCodeEntered = o.optString("peerCodeEntered"),
                deviceName = o.optString("deviceName"),
                linkedAtMs = System.currentTimeMillis()
            )
            val old = btLinks.put(key, link)
            if (old != null && old.socket != socket) try { old.socket.close() } catch (_: Exception) {}
            pruneBtLinks()
        } catch (_: Exception) {}
    }

    private fun pruneBtLinks() {
        val now = System.currentTimeMillis()
        val it = btLinks.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val stale = now - e.value.linkedAtMs > LINK_TTL_MS + 60_000L
            val dead = try { !e.value.socket.isConnected } catch (_: Exception) { true }
            if (stale || dead) {
                if (stale) try { e.value.socket.close() } catch (_: Exception) {}
                btLinks.remove(e.key, e.value)
            }
        }
    }

    private fun findBtLinkForPeer(memberId: String, pubKey: String, btMac: String): BtLink? {
        val now = System.currentTimeMillis()
        pruneBtLinks()
        for (l in btLinks.values) {
            if (now - l.linkedAtMs > LINK_TTL_MS) continue
            if (memberId.isNotBlank() && l.peerMemberId == memberId) return l
            if (pubKey.isNotBlank() && l.peerPubKey == pubKey) return l
            if (isRealMac(btMac) && l.remoteMac.equals(btMac, ignoreCase = true)) return l
        }
        return null
    }

    private fun findFreshBtLink(preferredMemberIds: List<String>): BtLink? {
        pruneBtLinks()
        val now = System.currentTimeMillis()
        val valid = btLinks.values.filter { now - it.linkedAtMs <= LINK_TTL_MS }
        for (id in preferredMemberIds) {
            val hit = valid.firstOrNull { it.peerMemberId == id }
            if (hit != null) return hit
        }
        return valid.maxByOrNull { it.linkedAtMs }
    }

    private class BtAttemptResult(val anySocketConnected: Boolean, val realLinked: Boolean)

    @SuppressLint("MissingPermission")
    private fun attemptRealBluetooth(app: Context, myCode: String, preferredMacs: Set<String>, maxBudgetMs: Long): BtAttemptResult {
        val adapter = try { BluetoothAdapter.getDefaultAdapter() } catch (_: Exception) { null }
            ?: return BtAttemptResult(false, false)
        val enabled = try { adapter.isEnabled } catch (_: Exception) { false }
        if (!enabled || !hasConnectPermission(app)) return BtAttemptResult(false, false)

        val deadline = System.currentTimeMillis() + maxBudgetMs
        val attemptedMacs = ConcurrentHashMap.newKeySet<String>()
        val discoveredMacs = CopyOnWriteArraySet<String>()
        val anySocketConnected = AtomicBoolean(false)

        fun connectOne(mac: String): BtLink? {
            if (!isRealMac(mac) || mac.equals("02:00:00:00:00:00", true)) return null
            if (!attemptedMacs.add(mac.uppercase())) return null
            var socket: BluetoothSocket? = null
            try {
                if (Thread.currentThread().isInterrupted) return null
                val dev = adapter.getRemoteDevice(mac)
                socket = dev.createRfcommSocketToServiceRecord(SPP_UUID)
                val s = socket
                val fut = ioPool.submit<Boolean> {
                    try { s.connect(); true } catch (_: Exception) { false }
                }
                val ok = try {
                    fut.get(4200L, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    fut.cancel(true)
                    false
                }
                if (!ok || socket == null) {
                    try { socket?.close() } catch (_: Exception) {}
                    return null
                }
                anySocketConnected.set(true)
                val hs = exchangeBtHandshake(app, socket)
                if (hs != null) {
                    registerBtLink(socket, hs)
                    return findBtLinkForPeer(hs.optString("myMemberId"), hs.optString("myPubKey"), mac)
                }
            } catch (_: Exception) {
            }
            try { socket?.close() } catch (_: Exception) {}
            return null
        }

        // 后台 8 秒经典蓝牙发现（仅在具备扫描权限时），发现的新 MAC 也投入连接尝试
        val discoveryThread = Thread({
            var receiverRegistered = false
            val rx = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    try {
                        if (intent?.action != BluetoothDevice.ACTION_FOUND) return
                        val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }
                        try { dev?.address?.let { if (isRealMac(it)) discoveredMacs.add(it.uppercase()) } } catch (_: Exception) {}
                    } catch (_: Exception) {}
                }
            }
            try {
                if (hasScanPermission(app)) {
                    val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
                    if (Build.VERSION.SDK_INT >= 33) {
                        try {
                            app.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
                        } catch (_: Exception) {
                            app.registerReceiver(rx, filter)
                        }
                    } else {
                        app.registerReceiver(rx, filter)
                    }
                    receiverRegistered = true
                    try { if (adapter.isDiscovering) adapter.cancelDiscovery() } catch (_: Exception) {}
                    adapter.startDiscovery()
                }
            } catch (_: Exception) {}
            val discEnd = minOf(deadline, System.currentTimeMillis() + 8000L)
            while (System.currentTimeMillis() < discEnd) {
                for (m in discoveredMacs.toList()) {
                    if (m !in attemptedMacs && System.currentTimeMillis() < discEnd) {
                        try { connectOne(m) } catch (_: Exception) {}
                    }
                }
                Thread.sleep(500L)
            }
            if (receiverRegistered) try { app.unregisterReceiver(rx) } catch (_: Exception) {}
        }, "f2f-bt-discovery")
        discoveryThread.isDaemon = true
        discoveryThread.start()

        // 优先直连探针拿到的对端 MAC，其次已配对设备列表
        val priority = LinkedHashSet<String>()
        priority.addAll(preferredMacs)
        try { if (adapter.isDiscovering) adapter.cancelDiscovery() } catch (_: Exception) {}
        try {
            val bonded = adapter.bondedDevices ?: emptySet()
            bonded.forEach { d ->
                try { d.address?.let { if (isRealMac(it)) priority.add(it.uppercase()) } } catch (_: Exception) {}
            }
        } catch (_: Exception) {}

        // 并发连接（最多 6 个并行槽），任一有效对端链路建立即收敛
        val pool = Executors.newFixedThreadPool(6) { r ->
            Thread(r, "f2f-bt-connect-${threadSeq.getAndIncrement()}").apply { isDaemon = true }
        }
        try {
            val completion: CompletionService<BtLink?> = ExecutorCompletionService(pool)
            val pending = java.util.ArrayDeque<String>()
            val queuedMacs = HashSet<String>()
            for (m in priority) {
                if (queuedMacs.add(m)) pending.offer(m)
            }
            var active = 0
            while (System.currentTimeMillis() < deadline) {
                for (m in discoveredMacs) {
                    if (queuedMacs.add(m)) pending.offer(m)
                }
                while (active < 6) {
                    val mac = pending.pollFirst() ?: break
                    completion.submit { connectOne(mac) }
                    active++
                }
                if (active == 0) {
                    if (!discoveryThread.isAlive && pending.isEmpty()) break
                    Thread.sleep(200L)
                    continue
                }
                val remainMs = deadline - System.currentTimeMillis()
                if (remainMs <= 0) break
                val fut = completion.poll(minOf(remainMs, 800L).coerceAtLeast(50L), TimeUnit.MILLISECONDS) ?: continue
                active--
                val link = try { fut.get(10, TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
                if (link != null) {
                    // 已拿到本 App 对端真蓝牙链路，优先采用，不再等待耳机等无关设备超时
                    break
                }
            }
        } finally {
            pool.shutdownNow()
            try { adapter.cancelDiscovery() } catch (_: Exception) {}
        }

        val nowLink = findFreshBtLink(emptyList())
        return BtAttemptResult(anySocketConnected.get(), nowLink != null)
    }

    // ---------------- HTTP 并行收发与建家合并 ----------------

    private fun buildF2fBody(
        store: FamilyStore,
        reqId: String,
        pass: String,
        myCode: String,
        peerCodeEntered: String,
        btMac: String,
        f2fWindow: Boolean,
        familyId: String,
        ownUrls: List<String>,
        pull: Boolean
    ): JSONObject {
        val mid = store.myMemberId()
        val pub = store.pubKey()
        return JSONObject().apply {
            put("reqId", reqId)
            put("pass", pass)
            put("myCode", myCode)
            put("peerCodeEntered", peerCodeEntered)
            put("myCodeSig", CryptoBox.signString(store.privateSeed(), "F2F_CODE|$myCode|$mid|$pub"))
            put("joinerMemberId", mid)
            put("joinerPubB64", pub)
            put("joinerName", store.deviceName())
            put("btMac", btMac)
            put("f2fWindow", f2fWindow)
            put("familyId", familyId)
            put("urls", JSONArray(ownUrls))
            put("pull", pull)
            put("allowAutoCode", true)
        }
    }

    private fun runProbeWave(
        urls: List<String>,
        myCode: String,
        btMac: String,
        myMid: String,
        out: ConcurrentHashMap<String, JSONObject>
    ) {
        if (urls.isEmpty()) return
        val pool = Executors.newFixedThreadPool(6) { r ->
            Thread(r, "f2f-probe-${threadSeq.getAndIncrement()}").apply { isDaemon = true }
        }
        try {
            val body = JSONObject().put("probe", true).put("myCode", myCode).put("btMac", btMac).put("myMemberId", myMid)
                .toString().toByteArray(Charsets.UTF_8)
            val tasks = urls.map { u ->
                pool.submit {
                    val r = postJson(u, "/api/v1/f2f", body, 2000, 3000)
                    if (r != null && r.first in 200..299 && r.second != null && r.second!!.optBoolean("ok")) {
                        val ro = r.second!!
                        if (ro.optString("memberId") != myMid && ro.optString("memberId").isNotBlank()) {
                            out[u] = ro
                        }
                    }
                }
            }
            tasks.forEach { try { it.get(4500L, TimeUnit.MILLISECONDS) } catch (_: Exception) {} }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun runHttpWave(
        engine: FamilyEngine,
        store: FamilyStore,
        app: Context,
        urls: List<String>,
        body: ByteArray,
        budgetMs: Long,
        state: WaveState
    ): String? {
        if (urls.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(6) { r ->
            Thread(r, "f2f-http-${threadSeq.getAndIncrement()}").apply { isDaemon = true }
        }
        try {
            val cs: CompletionService<HttpAttempt> = ExecutorCompletionService(pool)
            val total = urls.size
            urls.forEach { base -> cs.submit { val r = postJson(base, "/api/v1/f2f", body, 6000, 30000); HttpAttempt(base, r?.first ?: -1, r?.second) } }
            var done = 0
            val deadline = System.currentTimeMillis() + budgetMs
            while (done < total && System.currentTimeMillis() < deadline) {
                val remain = deadline - System.currentTimeMillis()
                val fut = cs.poll(minOf(remain, 2500L).coerceAtLeast(50L), TimeUnit.MILLISECONDS) ?: continue
                done++
                val att = try { fut.get(5, TimeUnit.SECONDS) } catch (_: Exception) { null } ?: continue
                val o = att.json ?: continue
                val base = att.base

                if (o.optBoolean("ok") && o.has("whitelist")) {
                    val ch = o.optString("channel", "bt_rfcomm")
                    val res = adoptFamilyPackage(app, store, engine, base, o, ch)
                    if (res.first) return res.second
                    synchronized(state.lock) { state.lastError = res.second }
                    continue
                }

                if (o.optBoolean("alreadyJoined", false)) {
                    val fid = o.optString("familyId")
                    if (store.isInFamily() && fid == store.familyId()) {
                        val mid = o.optString("memberId").ifBlank { o.optString("inviterMemberId") }
                        val rurls = extractUrls(o)
                        if (mid.isNotBlank()) store.learnPeerUrls(mid, rurls + base)
                        store.addManualUrl(base)
                        engine.scope.launch {
                            try { engine.runSyncRound(forceUrls = (rurls + base).distinct()) } catch (_: Exception) {}
                        }
                        val ch = o.optString("channel", "bt_rfcomm")
                        store.audit("f2f_pair_ok", "面对面配对完成并加入家庭「${store.familyName()}」", mid, store.deviceName())
                        return successMessage(ch)
                    }
                }

                val err = o.optString("error")
                if (o.optBoolean("retryable", false) || o.optString("stage") == "retry") {
                    synchronized(state.lock) { state.retryUrls.add(base) }
                }
                synchronized(state.lock) {
                    if (o.optBoolean("btOff", false)) state.sawBtOff = true
                    if (err.isNotBlank() && state.lastError.isBlank()) state.lastError = err
                    // 口令/编号错误优先级高于通用网络/协商提示
                    if (err.contains("口令不一致") || err.contains("编号") && err.contains("不对")) {
                        state.lastError = err
                    }
                }
            }
        } finally {
            pool.shutdownNow()
        }
        return null
    }

    private fun adoptFamilyPackage(
        app: Context,
        store: FamilyStore,
        engine: FamilyEngine,
        base: String,
        o: JSONObject,
        channel: String
    ): Pair<Boolean, String> {
        return try {
            val fid = o.getString("familyId")
            if (store.isInFamily() && store.familyId() != fid) {
                return Pair(false, "本机已加入其他家庭「${store.familyName()}」，请先退出后再建群")
            }
            val wlObj = o.getJSONObject("whitelist")
            val arr = if (wlObj.has("m")) wlObj.getJSONArray("m") else JSONArray()
            val wl = WhitelistOps.fromJsonArray(arr)
            if (store.isInFamily() && store.familyId() == fid) {
                store.mergeRemoteWhitelistFrom(arr)
            } else {
                store.adoptJoinedFamily(
                    o.getString("familyId"), o.getString("familyName"), wl,
                    o.getString("mediaKey"), o.getString("passSalt"), o.getString("passHash")
                )
            }
            var peerMid = o.optString("inviterMemberId").ifBlank { o.optString("memberId") }
            if (peerMid.isBlank()) peerMid = o.optString("peerMemberId")
            val respUrls = extractUrls(o)
            if (peerMid.isNotBlank()) store.learnPeerUrls(peerMid, respUrls + base)
            store.addManualUrl(base)
            store.audit("family_f2f_ok", "面对面三重核验通过加入家庭「${o.getString("familyName")}」", peerMid.ifBlank { "peer" }, store.deviceName())
            engine.scope.launch {
                try { engine.runSyncRound(forceUrls = (respUrls + base).distinct()) } catch (_: Exception) {}
            }
            Pair(true, successMessage(channel))
        } catch (e: Exception) {
            Pair(false, "入家包解析失败：${e.message ?: "unknown"}")
        }
    }

    private fun successMessage(channel: String): String = when (channel) {
        "bt_rfcomm" -> "三重核验通过！已连接并建立家庭互助（蓝牙 RFCOMM 已连接 + 口令一致 + 编号互核一致）"
        else -> "三重核验通过！已连接并建立家庭互助（通道：Wi-Fi 近场直连 + 双端蓝牙已开启且均在面对面模式互核）"
    }

    private fun buildFamilyPackage(
        app: Context,
        store: FamilyStore,
        engine: FamilyEngine,
        joinerMid: String,
        channel: String,
        realBt: Boolean
    ): JSONObject {
        val pm = store.passMeta()
        val myCode = myShortCode(app)
        val myMid = store.myMemberId()
        val pub = store.pubKey()
        val ch = when {
            channel == "bt_rfcomm" || realBt -> "bt_rfcomm"
            else -> "wifi_nearfield_bt_on"
        }
        return JSONObject().apply {
            put("ok", true)
            put("familyId", store.familyId())
            put("familyName", store.familyName())
            put("whitelist", JSONObject().put("m", WhitelistOps.toJsonArray(store.whitelist())))
            put("mediaKey", store.mediaKey())
            put("passSalt", pm.first)
            put("passHash", pm.second)
            put("inviterMemberId", myMid)
            put("memberId", myMid)
            put("myCode", myCode)
            put("myCodeSig", CryptoBox.signString(store.privateSeed(), "F2F_CODE|$myCode|$myMid|$pub"))
            put("btMac", localBtMac())
            put("btChannel", ch)
            put("channel", ch)
            put("urls", JSONArray(engine.ownUrls() + listOfNotNull(engine.tailscaleIp()?.let { "http://$it:${engine.serverPort}" })))
        }
    }

    private fun addOrUpdatePeerInWhitelist(app: Context, store: FamilyStore, memberId: String, name: String, pubKeyB64: String) {
        val local = HashMap(store.whitelist())
        val ver = WhitelistOps.nextVersion(local)
        val record = MemberRecord.signedRecord(
            memberId, name.take(40), pubKeyB64, ver, false,
            store.myMemberId(), store.privateSeed(), store.pubKey()
        )
        local[memberId] = record
        val obj = JSONObject().put("m", WhitelistOps.toJsonArray(local))
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("whitelist_json", obj.toString()).commit()
        store.audit("member_join", "面对面核验批准新成员「$name」加入家庭", memberId, store.deviceName())
    }

    // ---------------- 弹窗确认（被动接收方本机未输入口令时） ----------------

    private fun promptLocalConfirm(
        app: Context,
        joinerName: String,
        peerCode: String,
        myTrueCode: String,
        prefilledPeerCode: String
    ): Pair<String, String>? {
        val latch = CountDownLatch(1)
        val passHolder = arrayOf("")
        val codeHolder = arrayOf("")
        val holder = arrayOfNulls<AlertDialog>(1)
        Handler(Looper.getMainLooper()).post {
            try {
                val density = app.resources.displayMetrics.density
                val pad = (16 * density).toInt()
                val container = LinearLayout(app).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(pad, pad / 2, pad, 0)
                }
                val passEt = EditText(app).apply {
                    hint = "输入你这边设置的面对面口令"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                val codeEt = EditText(app).apply {
                    hint = "对方编号（如 ABCD-EFGH）"
                    setText(prefilledPeerCode)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                container.addView(passEt)
                container.addView(codeEt)

                val dlg = AlertDialog.Builder(app, android.R.style.Theme_Material_Light_Dialog_Alert)
                    .setTitle("有人向你发起面对面连接")
                    .setMessage("对方「$joinerName」请求建立家庭互助。\n你的编号：$myTrueCode\n对方编号：$peerCode\n请输入你的口令并核对对方编号后点「确定」：")
                    .setView(container)
                    .setPositiveButton("确定") { _, _ ->
                        passHolder[0] = passEt.text?.toString() ?: ""
                        codeHolder[0] = codeEt.text?.toString() ?: ""
                        latch.countDown()
                    }
                    .setNegativeButton("取消") { _, _ ->
                        passHolder[0] = ""
                        latch.countDown()
                    }
                    .create()
                try {
                    if (Settings.canDrawOverlays(app)) {
                        dlg.window?.setType(
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            else WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
                        )
                    }
                } catch (_: Exception) {}
                dlg.setOnCancelListener { latch.countDown() }
                dlg.setOnDismissListener { latch.countDown() }
                holder[0] = dlg
                dlg.show()
            } catch (_: Exception) {
                passHolder[0] = ""
                latch.countDown()
            }
        }
        val finished = try { latch.await(25, TimeUnit.SECONDS) } catch (_: InterruptedException) { false }
        Handler(Looper.getMainLooper()).post {
            try { holder[0]?.let { if (it.isShowing) it.dismiss() } } catch (_: Exception) {}
        }
        if (!finished) return null
        val p = passHolder[0].trim()
        if (!FaceToFacePolicy.passcodeValid(p)) return null
        return Pair(p, codeHolder[0].trim())
    }

    // ---------------- 小工具 ----------------

    private fun freshLocalPass(): String? {
        val t = localPassAtMs
        return if (System.currentTimeMillis() - t <= PASS_TTL_MS && localPassForVerify.isNotBlank()) localPassForVerify else null
    }

    private fun freshLocalPeerCode(): String? {
        val t = localPeerCodeAtMs
        return if (t > 0L && System.currentTimeMillis() - t <= PASS_TTL_MS) localPeerCodeEntered else null
    }

    private fun isLocalF2fWindowActive(): Boolean = System.currentTimeMillis() < f2fWindowUntilMs

    private fun hasConnectPermission(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        else true

    private fun hasScanPermission(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        else ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun isBtRadioOn(): Boolean {
        return try {
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: return false
            val app = appContext
            if (app != null && !hasConnectPermission(app)) return false
            adapter.isEnabled
        } catch (_: Exception) { false }
    }

    @SuppressLint("MissingPermission")
    private fun localBtMac(): String {
        return try {
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: return ""
            if (appContext != null && !hasConnectPermission(appContext!!)) return ""
            adapter.address ?: ""
        } catch (_: Exception) { "" }
    }

    private fun isRealMac(mac: String): Boolean =
        mac.matches(Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$"))

    private fun okProbeJson(app: Context): JSONObject {
        val store = FamilyStore.get(app)
        return JSONObject().apply {
            put("ok", true)
            put("memberId", store.myMemberId())
            put("deviceName", store.deviceName())
            put("btMac", localBtMac())
            put("f2fWindow", isLocalF2fWindowActive())
        }
    }

    private fun extractUrls(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        val arr: JSONArray? = o.optJSONArray("urls")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i)
                if (s.isNotBlank()) out.add(s)
            }
        }
        return out
    }

    private fun postJson(baseUrl: String, path: String, body: ByteArray, connectTimeoutMs: Int, readTimeoutMs: Int): Pair<Int, JSONObject?>? {
        var conn: HttpURLConnection? = null
        return try {
            val clean = baseUrl.trim().trimEnd('/')
            if (clean.isEmpty()) return null
            conn = URL(clean + path).openConnection() as HttpURLConnection
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Connection", "close")
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { s ->
                val buf = java.io.ByteArrayOutputStream()
                val tmp = ByteArray(4096)
                var total = 0
                while (true) {
                    val n = s.read(tmp)
                    if (n < 0) break
                    total += n
                    if (total > 2_000_000) break
                    buf.write(tmp, 0, n)
                }
                buf.toByteArray()
            } ?: ByteArray(0)
            val text = String(bytes, Charsets.UTF_8)
            val json = try { JSONObject(text) } catch (_: Exception) { null }
            Pair(code, json)
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun errBytes(msg: String): ByteArray = failObj(msg).toByteArraySafe()

    private fun failObj(msg: String): JSONObject = JSONObject().put("ok", false).put("error", msg)

    private fun JSONObject.toByteArraySafe(): ByteArray = this.toString().toByteArray(Charsets.UTF_8)

    /** 当 LanDiscovery 尚无邻居时的局域网 /24 兜底发现：并发 TCP 探测服务端口，再用 f2f probe 确认是本 App。 */
    private fun scanSubnetCandidates(app: Context, engine: FamilyEngine, ownUrls: Set<String>): List<String> {
        val subnets = LinkedHashSet<String>()
        try {
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifs.hasMoreElements()) {
                val ni = ifs.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val h = addrs.nextElement().hostAddress ?: continue
                    if (h.contains(":") || h.startsWith("127.") || h.startsWith("169.254.")) continue
                    val parts = h.split(".")
                    if (parts.size == 4) {
                        subnets.add("${parts[0]}.${parts[1]}.${parts[2]}.")
                    }
                }
            }
        } catch (_: Exception) {}
        if (subnets.isEmpty()) return emptyList()
        val prefix = subnets.first()
        val store = FamilyStore.get(app)
        val port = store.port()
        val openBases = CopyOnWriteArraySet<String>()
        val pool = Executors.newFixedThreadPool(64) { r ->
            Thread(r, "f2f-subnet-${threadSeq.getAndIncrement()}").apply { isDaemon = true }
        }
        try {
            val tasks = (1..254).map { i ->
                val base = "http://$prefix$i:$port"
                if (ownUrls.contains(base)) null else pool.submit {
                    try {
                        java.net.Socket().use { s ->
                            s.connect(java.net.InetSocketAddress("$prefix$i", port), 350)
                            openBases.add(base)
                        }
                    } catch (_: Exception) {}
                }
            }
            tasks.forEach { try { it?.get(1200L, TimeUnit.MILLISECONDS) } catch (_: Exception) {} }
        } finally {
            pool.shutdownNow()
        }
        if (openBases.isEmpty()) return emptyList()
        val verified = ConcurrentHashMap<String, JSONObject>()
        runProbeWave(openBases.toList().take(24), myShortCode(app), localBtMac(), store.myMemberId(), verified)
        return verified.keys.toList()
    }
}
