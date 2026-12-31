package com.neubofy.veto.family.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Zero-config local Wi-Fi discovery of family peers using Android NSD (_familyguard._tcp.). */
class NsdHelper(private val ctx: Context, private val familyIdProvider: () -> String, private val myMemberIdProvider: () -> String, private val ownPortProvider: () -> Int) {
    companion object {
        const val SERVICE_TYPE = "_familyguard._tcp."
    }

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val knownServices = ConcurrentHashMap<String, NsdServiceInfo>()

    fun start() {
        try {
            val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
            nsdManager = nsd
            val info = NsdServiceInfo().apply {
                serviceName = "FG_${myMemberIdProvider().take(8)}"
                serviceType = SERVICE_TYPE
                port = ownPortProvider()
            }
            val reg = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            registrationListener = reg
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg)

            val disc = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    if (service.serviceType != SERVICE_TYPE) return
                    if (service.serviceName.startsWith("FG_${myMemberIdProvider().take(8)}")) return
                    knownServices[service.serviceName] = service
                    try { nsd.resolveService(service, createResolveListener()) } catch (_: Exception) {}
                }
                override fun onServiceLost(service: NsdServiceInfo) { knownServices.remove(service.serviceName) }
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            discoveryListener = disc
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, disc)
        } catch (_: Exception) {}
    }

    private fun createResolveListener(): NsdManager.ResolveListener {
        return object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                try {
                    val host = serviceInfo.host?.hostAddress ?: return
                    val port = serviceInfo.port
                    if (port <= 0) return
                    val url = "http://$host:$port"
                    // Ping to verify family ID before learning this URL
                    val r = PeerClient.get(url, "/api/v1/ping", connectTimeoutMs = 1500, readTimeoutMs = 3000) ?: return
                    if (r.code != 200) return
                    val o = JSONObject(String(r.body))
                    val fid = familyIdProvider()
                    val mid = o.optString("memberId")
                    if (fid.isNotBlank() && o.optString("familyId") == fid && mid.isNotBlank() && mid != myMemberIdProvider()) {
                        // Store learned URLs via FamilyStore singleton
                        val storeCls = Class.forName("com.neubofy.veto.family.core.FamilyStore")
                        val inst = storeCls.getMethod("get", Context::class.java).invoke(null, ctx)
                        storeCls.getMethod("learnPeerUrls", String::class.java, List::class.java).invoke(inst, mid, listOf(url))
                    }
                } catch (_: Exception) {}
            }
        }
    }

    fun stop() {
        try {
            discoveryListener?.let { nsdManager?.stopServiceDiscovery(it) }
            registrationListener?.let { nsdManager?.unregisterService(it) }
        } catch (_: Exception) {}
        discoveryListener = null
        registrationListener = null
    }
}
