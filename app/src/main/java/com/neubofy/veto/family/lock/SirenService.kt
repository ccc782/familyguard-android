package com.neubofy.veto.family.lock

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.neubofy.veto.R
import java.io.File
import java.io.FileOutputStream

class SirenService : Service() {
    companion object {
        const val ACTION_START = "com.neubofy.veto.family.SIREN_START"
        const val ACTION_STOP = "com.neubofy.veto.family.SIREN_STOP"
        private const val CHANNEL = "family_siren_channel"
        private const val NOTIF_ID = 7781

        @Volatile var playing: Boolean = false
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, SirenService::class.java).setAction(ACTION_START)
            androidx.core.content.ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            try { ctx.startService(Intent(ctx, SirenService::class.java).setAction(ACTION_STOP)) } catch (_: Exception) {}
        }

        private fun ensureSirenFile(ctx: Context): File {
            val f = File(ctx.filesDir, "siren_loud.wav")
            if (f.exists() && f.length() > 100_000) return f
            // Generate a 6-second alternating high-intensity siren sweep WAV (22050 Hz mono PCM16)
            val rate = 22050
            val seconds = 6
            val total = rate * seconds
            val samples = ShortArray(total)
            var phase = 0.0
            for (i in 0 until total) {
                val t = i.toDouble() / rate
                val cycle = (t % 1.5) / 1.5
                val freq = if (cycle < 0.5) 950.0 + (cycle / 0.5) * 1050.0 else 2000.0 - ((cycle - 0.5) / 0.5) * 1050.0
                phase += 2.0 * Math.PI * freq / rate
                // Rich harmonic siren sound (fundamental + 2nd + 3rd harmonic, clipped loud)
                val v = kotlin.math.sin(phase) * 0.62 + kotlin.math.sin(2 * phase) * 0.25 + kotlin.math.sin(3 * phase) * 0.13
                samples[i] = (v * 32000).toInt().coerceIn(-32767, 32767).toShort()
            }
            val dataBytes = samples.size * 2
            val header = ByteArray(44)
            fun wStr(off: Int, s: String) { s.forEachIndexed { idx, c -> header[off + idx] = c.code.toByte() } }
            fun wInt(off: Int, v: Int) {
                header[off] = (v and 0xff).toByte(); header[off + 1] = ((v shr 8) and 0xff).toByte()
                header[off + 2] = ((v shr 16) and 0xff).toByte(); header[off + 3] = ((v shr 24) and 0xff).toByte()
            }
            fun wShort(off: Int, v: Int) { header[off] = (v and 0xff).toByte(); header[off + 1] = ((v shr 8) and 0xff).toByte() }
            wStr(0, "RIFF"); wInt(4, 36 + dataBytes); wStr(8, "WAVE"); wStr(12, "fmt ")
            wInt(16, 16); wShort(20, 1); wShort(22, 1); wInt(24, rate); wInt(28, rate * 2); wShort(32, 2); wShort(34, 16)
            wStr(36, "data"); wInt(40, dataBytes)
            FileOutputStream(f).use { out ->
                out.write(header)
                val bb = java.nio.ByteBuffer.allocate(dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                bb.asShortBuffer().put(samples)
                out.write(bb.array())
            }
            return f
        }
    }

    private var player: MediaPlayer? = null
    @Volatile private var running = false
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val volumeKeeper = object : Runnable {
        override fun run() {
            if (!running) return
            forceMaxVolume()
            handler.postDelayed(this, 2000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "防盗警报", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSiren()
            else -> startSiren()
        }
        return START_STICKY
    }

    private fun startSiren() {
        if (running) return
        running = true
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notifications).setContentTitle("防盗警报正在响铃").setOngoing(true).build()
        try {
            androidx.core.app.ServiceCompat.startForeground(
                this, NOTIF_ID, n,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            )
        } catch (_: Exception) {
            try { startForeground(NOTIF_ID, n) } catch (_: Exception) {}
        }
        forceMaxVolume()
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            try { am.ringerMode = AudioManager.RINGER_MODE_NORMAL } catch (_: Exception) {}
            val mp = MediaPlayer()
            mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            mp.setDataSource(ensureSirenFile(this).absolutePath)
            mp.isLooping = true
            mp.prepare()
            mp.start()
            player = mp
            playing = true
        } catch (_: Exception) {}
        handler.post(volumeKeeper)
    }

    private fun forceMaxVolume() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxV = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, maxV, 0)
        } catch (_: Exception) {}
    }

    private fun stopSiren() {
        running = false
        playing = false
        handler.removeCallbacks(volumeKeeper)
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running = false; playing = false
        try { player?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
