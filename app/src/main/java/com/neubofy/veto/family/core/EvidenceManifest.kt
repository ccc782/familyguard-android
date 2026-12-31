package com.neubofy.veto.family.core

import com.neubofy.veto.family.crypto.CryptoBox
import org.json.JSONArray
import org.json.JSONObject

data class MediaItem(
    val mediaId: String,
    val kind: String, // photo | audio | video
    val fileName: String,
    val size: Long,
    val sha256: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("mediaId", mediaId)
        put("kind", kind)
        put("fileName", fileName)
        put("size", size)
        put("sha256", sha256)
    }

    companion object {
        fun fromJson(o: JSONObject) = MediaItem(
            o.optString("mediaId"), o.optString("kind"), o.optString("fileName"),
            o.optLong("size", 0L), o.optString("sha256")
        )
    }
}

/**
 * Evidence manifest signed by the SOURCE device key. Because it is self-signed by the source,
 * other family phones holding a copy can re-serve it to offline peers without being able to forge it.
 */
data class EvidenceManifest(
    val evidenceId: String,
    val familyId: String,
    val sourceMemberId: String,
    val sourceDeviceName: String,
    val sourcePubB64: String,
    val reason: String,
    val ts: Long,
    val lat: Double?,
    val lon: Double?,
    val accuracy: Double?,
    val locationJson: String,
    val ipInfoJson: String,
    val simInfoJson: String,
    val battery: Int,
    val media: List<MediaItem>,
    val signature: String
) {
    fun canonical(): String {
        val mediaDigest = Canon.pack(media.map { Canon.pack(listOf(it.mediaId, it.kind, it.sha256, it.size.toString())) })
        return Canon.pack(
            listOf(
                "EVD1", evidenceId, familyId, sourceMemberId, sourcePubB64, reason,
                ts.toString(), (lat ?: 0.0).toString(), (lon ?: 0.0).toString(),
                (accuracy ?: 0.0).toString(), locationJson, ipInfoJson, simInfoJson,
                battery.toString(), mediaDigest
            )
        )
    }

    fun isSignatureValid(): Boolean = CryptoBox.verifyString(sourcePubB64, canonical(), signature)

    fun toJson(): JSONObject = JSONObject().apply {
        put("evidenceId", evidenceId)
        put("familyId", familyId)
        put("sourceMemberId", sourceMemberId)
        put("sourceDeviceName", sourceDeviceName)
        put("sourcePubB64", sourcePubB64)
        put("reason", reason)
        put("ts", ts)
        if (lat != null) put("lat", lat) else put("lat", JSONObject.NULL)
        if (lon != null) put("lon", lon) else put("lon", JSONObject.NULL)
        if (accuracy != null) put("accuracy", accuracy) else put("accuracy", JSONObject.NULL)
        put("locationJson", locationJson)
        put("ipInfoJson", ipInfoJson)
        put("simInfoJson", simInfoJson)
        put("battery", battery)
        val arr = JSONArray()
        media.forEach { arr.put(it.toJson()) }
        put("media", arr)
        put("signature", signature)
    }

    companion object {
        fun fromJson(o: JSONObject): EvidenceManifest {
            val list = ArrayList<MediaItem>()
            val arr = o.optJSONArray("media") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                list.add(MediaItem.fromJson(m))
            }
            return EvidenceManifest(
                evidenceId = o.optString("evidenceId"),
                familyId = o.optString("familyId"),
                sourceMemberId = o.optString("sourceMemberId"),
                sourceDeviceName = o.optString("sourceDeviceName"),
                sourcePubB64 = o.optString("sourcePubB64"),
                reason = o.optString("reason"),
                ts = o.optLong("ts", 0L),
                lat = if (o.isNull("lat")) null else o.optDouble("lat"),
                lon = if (o.isNull("lon")) null else o.optDouble("lon"),
                accuracy = if (o.isNull("accuracy")) null else o.optDouble("accuracy"),
                locationJson = o.optString("locationJson"),
                ipInfoJson = o.optString("ipInfoJson"),
                simInfoJson = o.optString("simInfoJson"),
                battery = o.optInt("battery", -1),
                media = list,
                signature = o.optString("signature")
            )
        }
    }
}
