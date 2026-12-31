package com.neubofy.veto.family.core

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoordConvertTest {

    @Test
    fun wgs84ToGcj02_chinaPointHasReasonableOffset() {
        val (gLat, gLon) = CoordConvert.wgs84ToGcj02(30.0, 120.0)
        assertFalse(gLat == 30.0 && gLon == 120.0)
        val shift = CoordConvert.distanceMeters(30.0, 120.0, gLat, gLon)
        assertTrue("shift=$shift should be within 1000m", shift in 1.0..1000.0)
    }

    @Test
    fun wgs84ToGcj02_outsideChinaUnchanged() {
        // 东京经纬度（纬度 35.68，经度 139.69）
        val res = CoordConvert.wgs84ToGcj02(35.68, 139.69)
        assertEquals(35.68, res.first, 0.0)
        assertEquals(139.69, res.second, 0.0)
    }

    @Test
    fun distanceMeters_haversineAccuracy() {
        assertEquals(0.0, CoordConvert.distanceMeters(30.0, 120.0, 30.0, 120.0), 0.001)
        val oneDegLat = CoordConvert.distanceMeters(30.0, 120.0, 31.0, 120.0)
        assertEquals(111194.93, oneDegLat, 111194.93 * 0.01)
        // 北京—上海球面参考距离约 1067310 米
        val bjSh = CoordConvert.distanceMeters(39.9042, 116.4074, 31.2304, 121.4737)
        assertEquals(1067310.17, bjSh, 1067310.17 * 0.01)
    }

    @Test
    fun buildPoints_filtersInvalidAndPutsLocalFirstAndConvertsJson() {
        val now = 1_700_000_000_000L
        val live = linkedMapOf(
            "m_offline" to PeerLiveInfo(memberId = "m_offline", deviceName = "奶奶手机", lastSeenMs = now - 200_000L, battery = 40, lat = 31.0, lon = 121.0),
            "m_zero" to PeerLiveInfo(memberId = "m_zero", deviceName = "零点", lastSeenMs = now, lat = 0.0, lon = 0.0),
            "m_null1" to PeerLiveInfo(memberId = "m_null1", deviceName = "无纬度", lastSeenMs = now, lat = null, lon = 121.0),
            "m_null2" to PeerLiveInfo(memberId = "m_null2", deviceName = "无经度", lastSeenMs = now, lat = 30.5, lon = null),
            "m_online" to PeerLiveInfo(memberId = "m_online", deviceName = "哥哥手机", lastSeenMs = now - 10_000L, battery = 85, lat = 30.2, lon = 120.3, accuracy = 12.0)
        )
        val pts = FamilyMapModel.buildPoints(live, "me", "我的手机", 30.1, 120.1, 8.0, 90, now)
        assertEquals(3, pts.size)
        assertEquals("me", pts[0].id)
        assertTrue(pts[0].isLocal)
        assertTrue(pts[0].isOnline)
        assertEquals(90, pts[0].battery)

        val online = pts.first { it.id == "m_online" }
        assertTrue(online.isOnline)
        assertFalse(online.isLocal)
        assertTrue(online.gcjLat != 30.2 || online.gcjLon != 120.3)

        val offline = pts.first { it.id == "m_offline" }
        assertFalse(offline.isOnline)
        assertTrue(pts.none { it.id in listOf("m_zero", "m_null1", "m_null2") })

        val arr = JSONArray(FamilyMapModel.toJson(pts))
        assertEquals(3, arr.length())
        val o0 = arr.getJSONObject(0)
        assertEquals("me", o0.getString("id"))
        assertTrue(o0.getBoolean("isLocal"))
        assertEquals(pts[0].gcjLat, o0.getDouble("lat"), 1e-9)
        assertEquals(pts[0].gcjLon, o0.getDouble("lon"), 1e-9)
        assertTrue(o0.has("battery") && o0.has("lastSeenMs") && o0.has("accuracy") && o0.has("locked") && o0.has("isOnline") && o0.has("name"))
    }

    @Test
    fun buildPoints_nullLocalCoordOmitsLocalPoint() {
        val now = 1_700_000_000_000L
        val live = mapOf("p1" to PeerLiveInfo(memberId = "p1", deviceName = "家人", lastSeenMs = now, lat = 30.0, lon = 120.0))
        val pts = FamilyMapModel.buildPoints(live, "me", "我的手机", null, 120.0, null, -1, now)
        assertEquals(1, pts.size)
        assertFalse(pts[0].isLocal)
    }
}
