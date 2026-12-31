package com.neubofy.veto.transports

import android.content.Context
import com.neubofy.veto.R
import com.neubofy.veto.commands.ParserResult
import com.neubofy.veto.data.VetoLocation

class FamilyTransport(
    private val ctx: Context,
    val taskId: String? = null,
) : Transport<Unit>(Unit) {
    override val icon = R.drawable.ic_in_app
    override val title = R.string.transport_inapp_title
    override val description = "家庭手机点对点直连通道（无需 Google / 短信）"
    override val requiredPermissions = emptyList<com.neubofy.veto.permissions.Permission>()
    override fun getDestinationString(): String = "family"
    override fun isAllowed(parsed: ParserResult.Success): Boolean = true

    companion object {
        fun isConnected(context: Context): Boolean = true
    }

    override fun send(context: Context, msg: String, commandName: String?) {
        super.send(context, msg, commandName)
        context.logLocal("FamilyCmd", "[${commandName ?: ""}] $msg (task=${taskId ?: "-"})")
        taskId?.let { com.neubofy.veto.family.core.TaskRegistry.addResult(it, "message", msg) }
    }

    override fun sendNewLocation(context: Context, location: VetoLocation, commandName: String?) {
        context.logLocal("FamilyLoc", "${location.lat},${location.lon} acc=${location.accuracy}")
        taskId?.let {
            com.neubofy.veto.family.core.TaskRegistry.addResult(
                it, "location",
                org.json.JSONObject().put("lat", location.lat).put("lon", location.lon)
                    .put("accuracy", location.accuracy ?: 0).toString()
            )
        }
    }
}
