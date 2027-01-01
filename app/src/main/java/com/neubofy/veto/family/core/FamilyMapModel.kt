package com.neubofy.veto.family.core

import org.json.JSONArray
import org.json.JSONObject

data class MapPoint(
    val id: String,
    val name: String,
    val gcjLat: Double,
    val gcjLon: Double,
    val wgsLat: Double,
    val wgsLon: Double,
    val isLocal: Boolean,
    val battery: Int,
    val lastSeenMs: Long,
    val accuracy: Double,
    val locked: Boolean,
    val isOnline: Boolean
)

object FamilyMapModel {
    private fun validCoord(lat: Double?, lon: Double?): Boolean =
        lat != null && lon != null && !(lat == 0.0 && lon == 0.0)

    fun buildPoints(
        liveMap: Map<String, PeerLiveInfo>,
        localId: String,
        localName: String,
        localLat: Double?,
        localLon: Double?,
        localAcc: Double?,
        localBattery: Int,
        nowMs: Long
    ): List<MapPoint> {
        val out = ArrayList<MapPoint>()
        if (validCoord(localLat, localLon)) {
            val wLat = localLat!!
            val wLon = localLon!!
            val (gLat, gLon) = CoordConvert.wgs84ToGcj02(wLat, wLon)
            out.add(
                MapPoint(
                    id = localId,
                    name = localName,
                    gcjLat = gLat,
                    gcjLon = gLon,
                    wgsLat = wLat,
                    wgsLon = wLon,
                    isLocal = true,
                    battery = localBattery,
                    lastSeenMs = nowMs,
                    accuracy = localAcc ?: 0.0,
                    locked = liveMap[localId]?.locked ?: false,
                    isOnline = true
                )
            )
        }
        for ((id, info) in liveMap) {
            if (id == localId) continue // 本机只保留本地实时点，避免重复
            if (!validCoord(info.lat, info.lon)) continue
            val wLat = info.lat!!
            val wLon = info.lon!!
            val (gLat, gLon) = CoordConvert.wgs84ToGcj02(wLat, wLon)
            out.add(
                MapPoint(
                    id = id,
                    name = info.deviceName.ifBlank { id.take(8) },
                    gcjLat = gLat,
                    gcjLon = gLon,
                    wgsLat = wLat,
                    wgsLon = wLon,
                    isLocal = false,
                    battery = info.battery,
                    lastSeenMs = info.lastSeenMs,
                    accuracy = info.accuracy ?: 0.0,
                    locked = info.locked,
                    isOnline = PresencePolicy.isOnline(nowMs, info.lastSeenMs)
                )
            )
        }
        return out
    }

    fun toJson(points: List<MapPoint>): String {
        val arr = JSONArray()
        for (p in points) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("lat", p.gcjLat)
                    .put("lon", p.gcjLon)
                    .put("isLocal", p.isLocal)
                    .put("battery", p.battery)
                    .put("lastSeenMs", p.lastSeenMs)
                    .put("accuracy", p.accuracy)
                    .put("locked", p.locked)
                    .put("isOnline", p.isOnline)
            )
        }
        return arr.toString()
    }
}
