package com.neubofy.veto.family.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Looper
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.neubofy.veto.family.net.PeerClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object LocationAndRadio {
    data class Fix(val lat: Double, val lon: Double, val accuracy: Double, val provider: String, val timeMs: Long)

    private fun hasFine(ctx: Context) = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun hasCoarse(ctx: Context) = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /**
     * Pure selection rule for system last-known locations: pick the newest fix from GPS/NETWORK/PASSIVE
     * whose timestamp is within [maxAgeMs] and not unreasonably in the future.
     */
    private fun isValidCoord(f: Fix): Boolean =
        f.lat in -90.0..90.0 && f.lon in -180.0..180.0 && !(f.lat == 0.0 && f.lon == 0.0)

    fun selectRecentLastKnown(candidates: List<Fix>, nowMs: Long, maxAgeMs: Long = 30L * 60_000L): Fix? {
        return candidates.filter { f ->
            isValidCoord(f) &&
                f.timeMs > 0L && f.timeMs <= nowMs + 60_000L &&
                (maxAgeMs <= 0L || (nowMs - f.timeMs) <= maxAgeMs)
        }.maxWithOrNull(compareBy<Fix> { it.timeMs }.thenBy { -it.accuracy })
    }

    /** Pure policy: is a fresh fix accurate and recent enough to skip lastKnown fallback? */
    fun isFixAccurateEnough(f: Fix?, nowMs: Long, maxAccM: Double = 200.0, maxAgeMs: Long = 10L * 60_000L): Boolean {
        if (f == null) return false
        if (!isValidCoord(f)) return false
        if (f.accuracy <= 0.0 || f.accuracy > maxAccM) return false
        return f.timeMs in (nowMs - maxAgeMs)..(nowMs + 60_000L)
    }

    /** Pure policy for pipeline manifest location: good fresh fix first, else recent lastKnown, else fresh. */
    fun choosePipelineFix(fresh: Fix?, lastKnown: Fix?, nowMs: Long): Fix? {
        if (isFixAccurateEnough(fresh, nowMs)) return fresh
        if (lastKnown != null && isValidCoord(lastKnown) && lastKnown.timeMs > 0L) return lastKnown
        if (fresh != null && isValidCoord(fresh)) return fresh
        return null
    }

    /**
     * Lightweight suspend location fix (GPS + NETWORK only, max [timeoutMs] capped at 5s).
     * Falls back to newest system lastKnownLocation (within 30 minutes, non 0,0).
     */
    suspend fun freshLightFix(ctx: Context, timeoutMs: Long = 5000L): Fix? {
        val capMs = timeoutMs.coerceIn(500L, 5000L)
        val live = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try { freshFix(ctx, capMs, fallbackToLastKnown = false) } catch (_: Exception) { null }
        }
        if (isFixAccurateEnough(live, System.currentTimeMillis(), maxAccM = 500.0, maxAgeMs = capMs + 15_000L)) return live
        val lk = lastKnownFix(ctx, 30L * 60_000L)
        return choosePipelineFix(live, lk, System.currentTimeMillis())
    }

    /** Convenience entry point delegating to EvidenceHub's cached light-location refresh. */
    suspend fun refreshLightLocation(ctx: Context): JSONObject =
        com.neubofy.veto.family.core.EvidenceHub.get(ctx).refreshLightLocation(ctx)

    @SuppressLint("MissingPermission")
    fun lastKnownFix(ctx: Context, maxAgeMs: Long = 30L * 60_000L): Fix? {
        if (!hasFine(ctx) && !hasCoarse(ctx)) return null
        return try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            val candidates = ArrayList<Fix>()
            for (p in providers) {
                try {
                    val l: Location = lm.getLastKnownLocation(p) ?: continue
                    candidates.add(Fix(l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy.toDouble() else 9999.0, l.provider ?: p, l.time))
                } catch (_: Exception) {}
            }
            selectRecentLastKnown(candidates, System.currentTimeMillis(), maxAgeMs)
        } catch (_: Exception) { null }
    }

    @SuppressLint("MissingPermission")
    fun freshFix(ctx: Context, timeoutMs: Long = 9000L, fallbackToLastKnown: Boolean = true): Fix? {
        if (!hasFine(ctx) && !hasCoarse(ctx)) return if (fallbackToLastKnown) lastKnownFix(ctx) else null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val latch = CountDownLatch(1)
        var best: Location? = null
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                synchronized(this@LocationAndRadio) {
                    val cur = best
                    if (cur == null || (location.time >= cur.time - 5000L && location.accuracy < cur.accuracy) || location.time > cur.time + 5000L) best = location
                    if ((location.provider == LocationManager.GPS_PROVIDER && location.accuracy <= 30f) || location.accuracy <= 35f) latch.countDown()
                }
            }
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        val handler = android.os.Handler(Looper.getMainLooper())
        return try {
            handler.post {
                try {
                    if (hasFine(ctx) && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
                    if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
                } catch (_: Exception) {}
            }
            latch.await(timeoutMs.coerceAtLeast(500L), TimeUnit.MILLISECONDS)
            handler.post { try { lm.removeUpdates(listener) } catch (_: Exception) {} }
            best?.let { Fix(it.latitude, it.longitude, it.accuracy.toDouble(), it.provider ?: "fresh", it.time) }
                ?: (if (fallbackToLastKnown) lastKnownFix(ctx) else null)
        } catch (_: Exception) {
            try { handler.post { try { lm.removeUpdates(listener) } catch (_: Exception) {} } } catch (_: Exception) {}
            if (fallbackToLastKnown) lastKnownFix(ctx) else null
        }
    }

    /** Radio & Wi-Fi fingerprint bundle for multi-mode location and unfamiliar-network checks. */
    @SuppressLint("MissingPermission")
    fun collectRadioWifiJson(ctx: Context): JSONObject {
        val o = JSONObject()
        try {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
            o.put("wifiEnabled", wm.isWifiEnabled)
            val connInfo = wm.connectionInfo
            val ssid = (connInfo?.ssid ?: "").removePrefix("\"").removeSuffix("\"")
            o.put("ssid", ssid)
            o.put("bssid", connInfo?.bssid ?: "")
            val arr = JSONArray()
            val scans = try { wm.scanResults } catch (_: Exception) { null } ?: emptyList()
            scans.take(25).forEach { s ->
                val sname = s.SSID ?: ""
                if (sname.isNotBlank() && !sname.contains("unknown")) {
                    arr.put(JSONObject().put("bssid", s.BSSID ?: "").put("ssid", sname).put("level", s.level))
                }
            }
            o.put("nearWifi", arr)
        } catch (e: Exception) {
            o.put("wifiErr", e.javaClass.simpleName)
        }

        try {
            if (hasFine(ctx)) {
                val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                val cells = tm.allCellInfo ?: emptyList()
                val cellArr = JSONArray()
                for (c in cells.take(8)) {
                    when (c) {
                        is CellInfoLte -> {
                            val ci = c.cellIdentity
                            val sig = c.cellSignalStrength.dbm
                            cellArr.put(JSONObject().put("net", "LTE").put("mcc", ci.mccString ?: "460").put("mnc", ci.mncString ?: "").put("lac", ci.tac).put("cid", ci.ci).put("sig", sig).put("reg", c.isRegistered))
                        }
                        is CellInfoGsm -> {
                            val ci = c.cellIdentity
                            cellArr.put(JSONObject().put("net", "GSM").put("mcc", ci.mccString ?: "460").put("mnc", ci.mncString ?: "").put("lac", ci.lac).put("cid", ci.cid).put("sig", c.cellSignalStrength.dbm).put("reg", c.isRegistered))
                        }
                        is CellInfoWcdma -> {
                            val ci = c.cellIdentity
                            cellArr.put(JSONObject().put("net", "WCDMA").put("mcc", ci.mccString ?: "460").put("mnc", ci.mncString ?: "").put("lac", ci.lac).put("cid", ci.cid).put("sig", c.cellSignalStrength.dbm).put("reg", c.isRegistered))
                        }

                    }
                }
                o.put("cells", cellArr)
            }
        } catch (_: Exception) {}
        return o
    }

    fun wifiTrustKey(radioJson: JSONObject): String {
        val ssid = radioJson.optString("ssid", "")
        val bssid = radioJson.optString("bssid", "")
        return if (ssid.isBlank() || bssid.isBlank() || bssid == "02:00:00:00:00:00") "" else "$ssid|$bssid"
    }

    fun doImei(ctx: Context): String {
        return try {
            if (android.app.admin.DevicePolicyManager::class.java.isInstance(ctx.getSystemService(Context.DEVICE_POLICY_SERVICE))) {
                val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                val comp = android.content.ComponentName(ctx, com.neubofy.veto.receiver.DeviceAdminReceiver::class.java)
                if (dpm.isDeviceOwnerApp(ctx.packageName) && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                    val imei1 = try { tm.getImei(0) ?: "" } catch (_: Exception) { "" }
                    val imei2 = try { tm.getImei(1) ?: "" } catch (_: Exception) { "" }
                    if (imei1.isNotBlank() || imei2.isNotBlank()) return "$imei1${if (imei2.isNotBlank()) "/$imei2" else ""}"
                }
            }
            ""
        } catch (_: Exception) { "" }
    }

    /** Called on receiver family phone when GPS is absent/drifted: ask Amap IoT positioning API using uploaded radio/Wi-Fi fingerprint. */
    fun resolveWithAmap(amapKey: String, radioJson: JSONObject, diu: String = "familyguard"): JSONObject? {
        if (amapKey.isBlank()) return null
        val cells = radioJson.optJSONArray("cells") ?: JSONArray()
        val cellStrs = ArrayList<String>()
        for (i in 0 until cells.length()) {
            val c = cells.optJSONObject(i) ?: continue
            var sig = c.optInt("sig", -100)
            if (sig > 0) sig = sig * 2 - 113
            cellStrs.add(listOf(c.optString("mcc", "460"), c.optString("mnc", "0"), c.optString("lac"), c.optString("cid"), sig.toString(), "0").joinToString(","))
        }
        val wifiArr = radioJson.optJSONArray("nearWifi") ?: JSONArray()
        val wifiStrs = ArrayList<String>()
        for (i in 0 until wifiArr.length()) {
            val w = wifiArr.optJSONObject(i) ?: continue
            val mac = w.optString("bssid", "")
            val ssid = w.optString("ssid", "").replace("|", "_").replace(",", "_").replace("\n", " ")
            if (mac.isNotBlank() && mac != "02:00:00:00:00:00") wifiStrs.add("$mac,${w.optInt("level", -80)},$ssid,0")
        }
        val ssidConn = radioJson.optString("ssid", "")
        val bssidConn = radioJson.optString("bssid", "")
        val mmac = if (bssidConn.isNotBlank() && bssidConn != "02:00:00:00:00:00") "$bssidConn,-40,$ssidConn,0" else ""
        val hasWifiList = wifiStrs.size >= 2

        val params = LinkedHashMap<String, String>()
        params["key"] = amapKey
        params["diu"] = diu
        params["cdma"] = "0"
        params["network"] = "LTE"
        params["output"] = "json"
        params["platform"] = "rest"
        params["show_fields"] = "formatted_address"
        params["accesstype"] = if (hasWifiList) "2" else "1"
        if (mmac.isNotBlank()) params["mmac"] = mmac
        if (hasWifiList) params["macs"] = wifiStrs.take(30).joinToString("|")
        if (cellStrs.isNotEmpty()) {
            params["bts"] = cellStrs[0]
            if (cellStrs.size > 1) params["nearbts"] = cellStrs.drop(1).joinToString("|")
        }
        val qs = params.entries.joinToString("&") { (k, v) -> URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8") }
        val urlStr = "https://restapi.amap.com/v5/position/IoT?$qs"
        var c: HttpURLConnection? = null
        return try {
            c = URL(urlStr).openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.connectTimeout = 7000
            c.readTimeout = 10000
            val code = c.responseCode
            if (code !in 200..299) return null
            val txt = c.inputStream.bufferedReader().readText()
            val o = JSONObject(txt)
            if (o.optString("status") != "1") return null
            val pos = o.optJSONObject("position") ?: return null
            val locStr = pos.optString("location", "") // lon,lat in GCJ-02
            val parts = locStr.split(",")
            if (parts.size < 2) return null
            val glon = parts[0].toDoubleOrNull() ?: return null
            val glat = parts[1].toDoubleOrNull() ?: return null
            val (wlat, wlon) = GeoUtils.gcj02ToWgs84(glat, glon)
            JSONObject().apply {
                put("lat", wlat); put("lon", wlon)
                put("accuracy", pos.optDouble("radius", 200.0))
                put("source", "amap_iot")
                put("address", pos.optString("formatted_address", ""))
            }
        } catch (_: Exception) { null } finally { try { c?.disconnect() } catch (_: Exception) {} }
    }
}
