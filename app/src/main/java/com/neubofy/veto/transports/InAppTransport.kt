package com.neubofy.veto.transports

import android.annotation.SuppressLint
import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.neubofy.veto.R
import com.neubofy.veto.commands.ParserResult
import com.neubofy.veto.permissions.PostNotificationsPermission

class InAppTransport(
    private val context: Context,
) : Transport<Unit>(Unit) {
    override val icon = R.drawable.ic_in_app
    override val title = R.string.transport_inapp_title
    override val description = "本机测试沙盒（结果写入本地日志）"
    override val requiredPermissions = emptyList<com.neubofy.veto.permissions.Permission>()
    override fun getDestinationString(): String = "inapp"
    override fun isAllowed(parsed: ParserResult.Success): Boolean = true
    override fun send(context: Context, msg: String, commandName: String?) {
        context.logLocal("InApp", "[$commandName] $msg")
    }
}

fun onTestCommandClicked(activity: AppCompatActivity) {
    com.neubofy.veto.family.ui.FamilyActivityLauncher.open(activity)
}
