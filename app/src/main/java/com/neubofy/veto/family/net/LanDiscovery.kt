package com.neubofy.veto.family.net

import android.content.Context
import com.neubofy.veto.family.core.FamilyStore
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

data class NearbyDevice(
    val memberId: String,
    val deviceName: String,
    val url: String,        // 如 "http://192.168.2.122:18765"
    val familyId: String,
    val sameFamily: Boolean,
    val lastSeenMs: Long
)

/** 同一 Wi-Fi 下基于 UDP 广播的零配置互发现与同家庭地址自学习。 */
class LanDiscovery(
    private val appContext: Context,
    private val store: FamilyStore,
    private val portProvider: () -> Int
) {
    companion object {
        private const val PORT = 18888
        private const val APP_TAG = "family_guard"
        private const val EXPIRE_MS = 15_000L
    }

    private val devices = ConcurrentHashMap<String, NearbyDevice>()
    private val learnedKeys = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var running = false
    @Volatile private var recvSocket: DatagramSocket? = null
    @Volatile private var sendSocket: DatagramSocket? = null
    private var recvThread: Thread? = null
    private var sendThread: Thread? = null

    @Synchronized
    fun start() {
        if (running) return
        running = true

        // 部分机型端口可能被占用，降级到随机端口接收也不影响发送广播
        val rs = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 1500
                bind(InetSocketAddress(PORT))
            }
        } catch (_: Exception) {
            try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1500
                    bind(InetSocketAddress(0))
                }
            } catch (_: Exception) { null }
        }
        recvSocket = rs

        recvThread = thread(isDaemon = true, name = "LanDiscovery-Rx") {
            val buf = ByteArray(2048)
            while (running && rs != null) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    rs.receive(p)
                    handlePacket(String(p.data, p.offset, p.length, Charsets.UTF_8), p.address?.hostAddress)
                } catch (_: java.net.SocketTimeoutException) {
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }

        sendThread = thread(isDaemon = true, name = "LanDiscovery-Tx") {
            var ss: DatagramSocket? = null
            try {
                ss = DatagramSocket().apply { broadcast = true }
                sendSocket = ss
            } catch (_: Exception) {}
            while (running) {
                try {
                    val s = ss
                    if (s != null) {
                        val data = buildBeacon().toByteArray(Charsets.UTF_8)
                        s.send(DatagramPacket(data, data.size, InetSocketAddress("255.255.255.255", PORT)))
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(3000L) } catch (_: InterruptedException) { break }
            }
        }
    }

    @Synchronized
    fun stop() {
        running = false
        try { recvSocket?.close() } catch (_: Exception) {}
        try { sendSocket?.close() } catch (_: Exception) {}
        recvThread?.interrupt()
        sendThread?.interrupt()
        recvThread = null
        sendThread = null
        recvSocket = null
        sendSocket = null
    }

    fun nearbyDevices(): List<NearbyDevice> {
        val now = System.currentTimeMillis()
        val myFid = store.familyId()
        return devices.values
            .filter { now - it.lastSeenMs <= EXPIRE_MS && it.memberId != store.myMemberId() }
            .map { it.copy(sameFamily = myFid.isNotBlank() && it.familyId == myFid) }
            .sortedByDescending { it.lastSeenMs }
    }

    private fun buildBeacon(): String {
        return JSONObject().apply {
            put("app", APP_TAG)
            put("v", 1)
            put("memberId", store.myMemberId())
            put("deviceName", store.deviceName())
            put("pubKey", store.pubKey())
            put("familyId", store.familyId())
            put("port", portProvider())
            put("lanIp", localWifiIpv4() ?: "")
        }.toString()
    }

    private fun handlePacket(raw: String, sourceIp: String?) {
        try {
            val o = JSONObject(raw)
            if (o.optString("app") != APP_TAG) return
            val mid = o.optString("memberId")
            if (mid.isBlank() || mid == store.myMemberId()) return
            val port = o.optInt("port", 18765)
            if (port !in 1..65535) return
            val lanIp = o.optString("lanIp").takeIf { it.isNotBlank() && !it.contains(":") } ?: sourceIp
            if (lanIp.isNullOrBlank()) return
            val fid = o.optString("familyId", "")
            val myFid = store.familyId()
            val same = myFid.isNotBlank() && fid == myFid
            val url = "http://$lanIp:$port"
            devices[mid] = NearbyDevice(
                memberId = mid,
                deviceName = o.optString("deviceName", "附近手机"),
                url = url,
                familyId = fid,
                sameFamily = same,
                lastSeenMs = System.currentTimeMillis()
            )
            // 同家庭设备自动学习局域网直连地址，仅在发现新 URL 时写盘一次
            if (same) {
                val key = "$mid|$url"
                if (learnedKeys.add(key)) {
                    val known = store.allPeerUrlsSnapshot()[mid] ?: emptyList()
                    if (!known.contains(url)) {
                        store.learnPeerUrls(mid, listOf(url))
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun localWifiIpv4(): String? {
        return try {
            val candidates = ArrayList<Pair<Int, String>>()
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifs.hasMoreElements()) {
                val ni = ifs.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                if (name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("ccmni") || name.startsWith("rmnet")) continue
                val priority = if (name.startsWith("wlan") || name.startsWith("wlp")) 0 else 1
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        val h = a.hostAddress
                        if (!h.isNullOrBlank() && !h.startsWith("127.") && !h.startsWith("169.254.")) {
                            candidates.add(priority to h)
                        }
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        } catch (_: Exception) { null }
    }
}
