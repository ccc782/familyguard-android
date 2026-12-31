package com.neubofy.veto.family.net

import android.content.Context
import com.neubofy.veto.family.core.CommandEnvelope
import com.neubofy.veto.family.core.FamilyStore
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.Collections

object PeerBroadcaster {

    fun candidateUrlsForTarget(store: FamilyStore, targetId: String): List<String> {
        if (targetId == "*" || targetId == "all") return store.allKnownPeerUrls().toList()
        return store.urlsForPeer(targetId)
    }

    suspend fun pushZipToPeers(store: FamilyStore, zip: ByteArray, excludeMemberId: String = ""): Int = coroutineScope {
        val urls = store.allKnownPeerUrls().toMutableList()
        val myOwnLocal = ownAddresses(store.port())
        val filtered = urls.filter { u -> u.removePrefix("http://").removePrefix("https://") !in myOwnLocal }
        val jobs = filtered.map { u ->
            async {
                val r = PeerClient.post(u, "/api/v1/evidence", zip, contentType = "application/zip", connectTimeoutMs = 3000, readTimeoutMs = 18000)
                if (r != null && r.code in 200..299) u else null
            }
        }
        jobs.mapNotNull { it.await() }.size
    }

    private fun ownAddresses(port: Int): Set<String> {
        val out = HashSet<String>()
        try {
            val ifs = java.net.NetworkInterface.getNetworkInterfaces()
            while (ifs.hasMoreElements()) {
                val ni = ifs.nextElement()
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    val h = a.hostAddress ?: continue
                    if (!h.contains(":")) out.add("$h:$port")
                }
            }
        } catch (_: Exception) {}
        out.add("127.0.0.1:$port")
        return out
    }

    var portProvider: () -> Int = { 18765 }

    /** Post signed envelope directly to target's known URLs; returns true if any endpoint accepted. */
    fun sendEnvelopeDirect(store: FamilyStore, env: CommandEnvelope): Boolean {
        val urls = candidateUrlsForTarget(store, env.targetId)
        for (u in urls.take(12)) {
            val r = PeerClient.post(u, "/api/v1/command", env.toJson().toString().toByteArray(), connectTimeoutMs = 3000, readTimeoutMs = 8000)
            if (r != null && r.code in 200..299) return true
        }
        return false
    }
}


