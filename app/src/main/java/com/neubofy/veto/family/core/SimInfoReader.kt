package com.neubofy.veto.family.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.neubofy.veto.family.crypto.CryptoBox
import org.json.JSONArray
import org.json.JSONObject

object SimInfoReader {

    data class SimSnapshot(val fingerprint: String, val summary: String, val json: JSONObject, val rawSimCount: Int)

    fun currentSimFingerprint(ctx: Context): String = snapshot(ctx).fingerprint

    fun snapshot(ctx: Context): SimSnapshot {
        val parts = ArrayList<String>()
        val listJson = JSONArray()
        var count = 0
        var iccidFound = false
        try {
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                val sm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                val subMgr = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
                val active = try { subMgr.activeSubscriptionInfoList } catch (_: Exception) { null }
                if (active != null && active.isNotEmpty()) {
                    for (s in active) {
                        count++
                        val slot = s.simSlotIndex
                        val carrier = s.carrierName?.toString() ?: ""
                        val mcc = try { s.mccString ?: "" } catch (_: Exception) { "" }
                        val mnc = try { s.mncString ?: "" } catch (_: Exception) { "" }
                        var icc = ""
                        var phone = ""
                        try {
                            val scopedTm = sm.createForSubscriptionId(s.subscriptionId)
                            icc = scopedTm.simSerialNumber ?: ""
                            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_PHONE_NUMBERS) == PackageManager.PERMISSION_GRANTED) {
                                phone = scopedTm.line1Number ?: ""
                            }
                        } catch (_: Exception) {}
                        if (icc.isNotBlank()) iccidFound = true
                        val hashPart = CryptoBox.sha256Hex("$carrier|$mcc|$mnc|$icc|${s.subscriptionId}".toByteArray()).take(16)
                        parts.add("slot$slot:$carrier:$hashPart")
                        listJson.put(JSONObject().apply {
                            put("slot", slot)
                            put("carrier", carrier)
                            put("mcc", mcc)
                            put("mnc", mnc)
                            put("iccidTail", if (icc.length >= 4) icc.takeLast(6) else "")
                            put("phoneTail", if (phone.length >= 4) phone.takeLast(6) else "")
                            put("iccReadable", icc.isNotBlank())
                        })
                    }
                } else {
                    val state = tm.simState
                    val carrier = try { tm.simOperatorName ?: "" } catch (_: Exception) { "" }
                    parts.add("noactive:$state:$carrier")
                    listJson.put(JSONObject().put("simState", state).put("carrier", carrier))
                }
            } else {
                parts.add("no_phone_permission")
            }
        } catch (e: Exception) {
            parts.add("err:" + e.javaClass.simpleName)
        }
        val fp = if (count == 0) "NO_SIM_OR_EMPTY" else CryptoBox.sha256Hex(parts.joinToString(";").toByteArray()).take(32)
        val summary = if (count == 0) "无活动SIM或未授权" else listJson.toString()
        val json = JSONObject().put("count", count).put("iccReadable", iccidFound).put("fingerprint", fp).put("sims", listJson)
        return SimSnapshot(fp, summary, json, count)
    }

    fun isSimStateAbsentBroadcast(stateExtra: String?): Boolean = stateExtra == "ABSENT" || stateExtra == "PERM_DISABLED"
}
