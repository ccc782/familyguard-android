package com.neubofy.veto

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent

class ClipHelperReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val b64 = intent.getStringExtra("b64") ?: return
        val txt = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
        val cm = context.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("family_guard", txt))
    }
}
