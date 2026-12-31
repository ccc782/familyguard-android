package com.neubofy.veto.transports

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun Context.logLocal(tag: String, msg: String) {
    try {
        val f = File(filesDir, "family_local.log")
        val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
        f.appendText("$ts [$tag] $msg\n")
        if (f.length() > 2_000_000) {
            val lines = f.readLines().takeLast(5000)
            f.writeText(lines.joinToString("\n") + "\n")
        }
    } catch (_: Exception) {}
}
