package com.neubofy.veto.family.triggers

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.neubofy.veto.family.core.FamilyStore
import com.neubofy.veto.family.lock.LockController
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional voice-call alert to PRE-CONFIGURED family numbers only (never accepts phone number from remote command).
 * Uses ACTION_CALL + speakerphone so voice channel works without mobile data and family hears现场声音.
 */
object AutoCaller {
    private val busy = AtomicBoolean(false)

    fun numbersWhitelist(ctx: Context): List<String> {
        val raw = FamilyStore.get(ctx).getSetting("autocall_numbers")
        return raw.split(",", ";", "，", " ").map { it.trim() }.filter { it.matches(Regex("^\\+?[0-9-]{3,20}$")) }.distinct()
    }

    fun triggerFamilyCall(ctx: Context, reason: String) {
        val store = FamilyStore.get(ctx)
        if (store.getSetting("autocall_enabled", "0") != "1") return
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return
        val nums = numbersWhitelist(ctx)
        if (nums.isEmpty() || !busy.compareAndSet(false, true)) return

        Thread {
            try {
                for (num in nums.take(4)) {
                    callOne(ctx, num)
                }
                lastCallRoundMs = System.currentTimeMillis()
            } finally {
                busy.set(false)
            }
        }.start()
    }

    @Volatile private var lastCallRoundMs = 0L

    @SuppressLint("MissingPermission")
    private fun callOne(ctx: Context, number: String) {
        if (System.currentTimeMillis() - lastCallRoundMs < 10 * 60_000L) return
        // Temporarily whitelist phone UI packages inside LockTask so system call screen isn't blocked
        val addedPkgs = ArrayList<String>()
        try {
            val dpm = LockController.dpm(ctx)
            if (LockController.isDeviceOwner(ctx) && FamilyStore.get(ctx).isLocked) {
                val current = dpm.getLockTaskPackages(adminComp(ctx)).toMutableList()
                val candidates = listOf("com.android.incallui", "com.android.dialer", "com.android.phone", ctx.packageName)
                candidates.forEach { p ->
                    try { ctx.packageManager.getPackageInfo(p, 0); if (!current.contains(p)) { current.add(p); addedPkgs.add(p) } } catch (_: Exception) {}
                }
                dpm.setLockTaskPackages(adminComp(ctx), current.toTypedArray())
            }
        } catch (_: Exception) {}

        val offHookLatch = java.util.concurrent.CountDownLatch(1)
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
            try { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL), 0) } catch (_: Exception) {}

            val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:" + number)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)

            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            var answered = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        if (state == TelephonyManager.CALL_STATE_OFFHOOK) { answered = true; offHookLatch.countDown() }
                    }
                }
                try {
                    tm.registerTelephonyCallback(ctx.mainExecutor, cb)
                    offHookLatch.await(35, java.util.concurrent.TimeUnit.SECONDS)
                    tm.unregisterTelephonyCallback(cb)
                } catch (_: Exception) { Thread.sleep(15_000L) }
            } else {
                Thread.sleep(20_000L)
            }
            // Keep speaker line open 25 seconds after answer for family to hear现场
            if (answered) Thread.sleep(25_000L) else Thread.sleep(8_000L)
            // Hangup via TelecomManager.endCall (requires ANSWER_PHONE_CALLS permission on API 28+) if granted, else let remote hangup
            if (Build.VERSION.SDK_INT >= 28 && ContextCompat.checkSelfPermission(ctx, "android.permission.ANSWER_PHONE_CALLS") == PackageManager.PERMISSION_GRANTED) {
                try {
                    val telecom = ctx.getSystemService(Context.TELECOM_SERVICE) as android.telecom.TelecomManager
                    telecom.endCall()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        } finally {
            try {
                val dpm = LockController.dpm(ctx)
                if (LockController.isDeviceOwner(ctx) && FamilyStore.get(ctx).isLocked && addedPkgs.isNotEmpty()) {
                    val rest = dpm.getLockTaskPackages(adminComp(ctx)).filter { !addedPkgs.contains(it) }.toTypedArray()
                    dpm.setLockTaskPackages(adminComp(ctx), rest)
                }
            } catch (_: Exception) {}
            if (FamilyStore.get(ctx).isLocked) LockController.launchLockScreen(ctx)
        }
    }

    private fun adminComp(ctx: Context): ComponentName =
        ComponentName(ctx, com.neubofy.veto.receiver.DeviceAdminReceiver::class.java)
}
