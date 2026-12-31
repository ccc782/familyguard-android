package com.neubofy.veto.commands

import android.app.admin.DevicePolicyManager
import android.content.Context
import com.neubofy.veto.R
import com.neubofy.veto.family.core.FamilyEngine
import com.neubofy.veto.permissions.DeviceAdminPermission
import com.neubofy.veto.transports.Transport

/** Ported remote wipe command (FMD delete / wipeData semantics) into Veto command engine. */
class WipeCommand(context: Context) : Command(context) {
    override val keyword = "wipe"
    override val usage = "wipe <confirmDeviceName>"
    override val icon = R.drawable.ic_notifications
    override val shortDescription = R.string.cmd_lock_description_short
    override val requiredPermissions = listOf(DeviceAdminPermission())

    override suspend fun <T> executeInternal(args: List<String>, transport: Transport<T>) {
        val store = com.neubofy.veto.family.core.FamilyStore.get(context)
        val expected = store.deviceName()
        if (args.firstOrNull() != expected) {
            transport.send(context, "已取消抹除：参数必须等于本机设备名「$expected」以防误触。", keyword)
            return
        }
        val engine = FamilyEngine.get(context)
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        transport.send(context, "正在发送抹除前最后位置并准备恢复出厂...", keyword)
        try {
            dpm.wipeData(DevicePolicyManager.WIPE_EXTERNAL_STORAGE)
        } catch (_: Exception) {
            try { dpm.wipeData(0) } catch (e: Exception) { transport.send(context, "抹除失败：${e.message}", keyword) }
        }
    }
}
