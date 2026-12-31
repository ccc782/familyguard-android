package com.neubofy.veto.family.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

object CaptureEngine {
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val photoMutex = Mutex()
    private val audioLock = Any()

    // ---- Continuous rolling loop state (background guard/lock only) ----
    private val loopMutex = Mutex()
    @Volatile private var continuousEnabled: Boolean = false
    @Volatile private var continuousEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var continuousRecorder: MediaRecorder? = null
    @Volatile private var continuousRecordingNow: Boolean = false

    // ---- One-shot recording state (isolated from background loop & housekeeping) ----
    private val oneShotMutex = Mutex()
    @Volatile private var oneShotActive: Boolean = false
    @Volatile private var oneShotRecorder: MediaRecorder? = null

    @Volatile var recordingActive: Boolean = false
        private set

    private val restartBackoffsMs = longArrayOf(1000L, 3000L, 5000L)

    @Volatile var onAudioInterruption: ((reason: String) -> Unit)? = null
    @Volatile private var callbackRegistered = false
    @Volatile private var lastSilenceTriggerMs = 0L
    private var registeredCallback: AudioManager.AudioRecordingCallback? = null
    private var audioGuardContext: Context? = null

    private fun updateRecordingFlagLocked() {
        recordingActive = continuousRecordingNow || oneShotActive
    }

    /** True when the continuous background recorder is actively recording. */
    fun isContinuousRecording(): Boolean = continuousRecordingNow || continuousEnabled

    /** True when any recorder (continuous loop or one-shot) is running. */
    fun isRecording(): Boolean = recordingActive

    /** Pure debounce policy required by kernel tests: fires only outside cooldown window. */
    fun shouldFireInterruption(lastMs: Long, nowMs: Long, cdMs: Long = 8000L): Boolean = nowMs - lastMs >= cdMs

    /** Pure debounce policy: avoids flooding onAudioInterruption on repeated mute callbacks. */
    fun shouldTriggerInterruption(lastMs: Long, nowMs: Long, cooldownMs: Long = 8000L): Boolean {
        if (cooldownMs <= 0L) return true
        if (lastMs <= 0L) return true
        return shouldFireInterruption(lastMs, nowMs, cooldownMs)
    }

    /** Pure backoff sequence for audio restart: 1s, 3s, 5s (then capped at 5s). */
    fun nextAudioBackoffMs(consecutiveFailures: Int): Long {
        val idx = (consecutiveFailures - 1).coerceIn(0, 2)
        return when (idx) {
            0 -> 1000L
            1 -> 3000L
            else -> 5000L
        }
    }

    fun registerAudioGuard(ctx: Context) {
        if (callbackRegistered) return
        synchronized(audioLock) {
            if (callbackRegistered) return
            try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val cb = object : AudioManager.AudioRecordingCallback() {
                    override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                        // Observe interruptions for either one-shot or continuous recordings.
                        if (!continuousEnabled && !oneShotActive) return
                        val ourSilenced = configs?.any { it.isClientSilenced } == true
                        if (ourSilenced || configs.isNullOrEmpty()) {
                            val now = System.currentTimeMillis()
                            if (shouldFireInterruption(lastSilenceTriggerMs, now, 8000L)) {
                                lastSilenceTriggerMs = now
                                // Debounced notification ONLY: never kill one-shot audio from this callback.
                                // Background loop recovery uses its own 1s/3s/5s backoff inside runContinuousLoop.
                                HandlerHolder.main.post {
                                    try {
                                        onAudioInterruption?.invoke("录音被系统静音或中断(isClientSilenced)")
                                    } catch (_: Exception) {}
                                }
                            }
                        }
                    }
                }
                am.registerAudioRecordingCallback(cb, HandlerHolder.main)
                registeredCallback = cb
                audioGuardContext = ctx.applicationContext
                callbackRegistered = true
            } catch (_: Exception) {}
        }
    }

    private object HandlerHolder {
        val main = Handler(Looper.getMainLooper())
    }

    fun releaseAudioGuard(ctx: Context) {
        val cb: AudioManager.AudioRecordingCallback?
        synchronized(audioLock) {
            cb = registeredCallback
            registeredCallback = null
            callbackRegistered = false
            audioGuardContext = null
        }
        if (cb != null) {
            try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.unregisterAudioRecordingCallback(cb)
            } catch (_: Exception) {}
        }
    }

    /** Full release of audio resources and interruption listener. */
    fun release(ctx: Context) {
        stopAllRecording()
        releaseAudioGuard(ctx)
    }

    // ==================== Camera ====================

    suspend fun captureBothPhotos(lifecycleOwner: LifecycleOwner): List<Pair<String, ByteArray>> {
        return photoMutex.withLock {
            val out = ArrayList<Pair<String, ByteArray>>()
            out.addAll(captureOneSafe(lifecycleOwner, front = false))
            delay(350L)
            out.addAll(captureOneSafe(lifecycleOwner, front = true))
            out
        }
    }

    private suspend fun captureOneSafe(owner: LifecycleOwner, front: Boolean): List<Pair<String, ByteArray>> {
        return withTimeoutOrNull(26_000L) {
            try { captureOne(owner, front) } catch (_: Exception) { emptyList() }
        } ?: emptyList()
    }

    /**
     * Bind ImageCapture together with a dummy Preview stream so the HAL runs a continuous frame stream
     * (exposure/3A converges before takePicture, eliminating ColorOS cold-start black frames).
     */
    private suspend fun captureOne(owner: LifecycleOwner, front: Boolean): List<Pair<String, ByteArray>> = withContext(Dispatchers.Main) {
        val ctx = owner as? Context ?: return@withContext emptyList()
        val provider: ProcessCameraProvider? = try {
            withContext(Dispatchers.IO) {
                ProcessCameraProvider.getInstance(ctx).get(8, TimeUnit.SECONDS)
            }
        } catch (_: Exception) { null }
        if (provider == null) return@withContext emptyList()

        val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        if (!provider.hasCamera(selector)) return@withContext emptyList()

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
        capture.targetRotation = Surface.ROTATION_0

        val surfaceTexture = SurfaceTexture(0)
        surfaceTexture.setDefaultBufferSize(1280, 960)
        // Consume preview frames so the SurfaceTexture buffer queue never backpressures the HAL stream.
        surfaceTexture.setOnFrameAvailableListener({ st ->
            try { st.updateTexImage() } catch (_: Exception) {}
        }, HandlerHolder.main)
        val dummySurface = Surface(surfaceTexture)

        val preview = Preview.Builder().build()
        preview.setSurfaceProvider(
            Preview.SurfaceProvider { request ->
                try {
                    request.provideSurface(dummySurface, cameraExecutor) { _ -> }
                } catch (_: Exception) {}
            }
        )

        var camera: Camera? = null
        try {
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(owner, selector, preview, capture)
            } catch (_: Exception) {
                return@withContext emptyList()
            }

            // Explicit cold-start preheat so exposure/3A converges before first shutter.
            delay(1800L)

            var acceptedRaw: ByteArray? = null
            var acceptedMean = 0.0
            val maxShots = 3
            for (attempt in 0 until maxShots) {
                val raw = takePictureWithTimeout(capture, 6000L)
                if (raw != null) {
                    val stats = computeLumaStats(raw)
                    if (stats != null) {
                        if (!isBlackImageStats(stats.first, stats.second)) {
                            acceptedRaw = raw
                            acceptedMean = stats.first
                            break
                        }
                        // Keep last non-null frame as fallback in case every attempt is dark.
                        if (acceptedRaw == null || stats.first > acceptedMean) {
                            acceptedRaw = raw
                            acceptedMean = stats.first
                        }
                    } else if (acceptedRaw == null) {
                        acceptedRaw = raw
                    }
                }
                if (attempt < maxShots - 1) delay(800L)
            }

            // Rear camera still too dark -> torch-assisted capture once.
            if (!front) {
                val curMean = computeLumaStats(acceptedRaw)?.first ?: acceptedMean
                if (acceptedRaw == null || curMean < 22.0) {
                    val cam = camera
                    if (cam != null) {
                        try {
                            runCatching { cam.cameraControl.enableTorch(true) }
                            delay(700L)
                            val torchRaw = takePictureWithTimeout(capture, 6000L)
                            if (torchRaw != null) {
                                val torchStats = computeLumaStats(torchRaw)
                                if (acceptedRaw == null || (torchStats != null && torchStats.first >= curMean)) {
                                    acceptedRaw = torchRaw
                                }
                            }
                        } finally {
                            runCatching { cam.cameraControl.enableTorch(false) }
                        }
                    }
                }
            }

            val finalRaw = acceptedRaw
            if (finalRaw != null) {
                val compressed = compressJpegOriented(ctx, finalRaw)
                val label = (if (front) "front_" else "back_") + System.currentTimeMillis() + ".jpg"
                listOf(Pair(label, compressed))
            } else emptyList()
        } finally {
            try { camera?.cameraControl?.let { runCatching { it.enableTorch(false) } } } catch (_: Exception) {}
            try { provider.unbindAll() } catch (_: Exception) {}
            try { dummySurface.release() } catch (_: Exception) {}
            try { surfaceTexture.release() } catch (_: Exception) {}
        }
    }

    private suspend fun takePictureWithTimeout(capture: ImageCapture, timeoutMs: Long): ByteArray? {
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<ByteArray?> { cont ->
                try {
                    capture.takePicture(cameraExecutor, object : ImageCapture.OnImageCapturedCallback() {
                        override fun onCaptureSuccess(image: ImageProxy) {
                            try {
                                val buf = image.planes[0].buffer
                                val bytes = ByteArray(buf.remaining())
                                buf.get(bytes)
                                if (cont.isActive) cont.resume(bytes)
                            } catch (_: Exception) {
                                if (cont.isActive) cont.resume(null)
                            } finally {
                                runCatching { image.close() }
                            }
                        }

                        override fun onError(exception: ImageCaptureException) {
                            if (cont.isActive) cont.resume(null)
                        }
                    })
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    /** Decode downsampled JPEG and compute mean luma (0..255) and max luma. Returns null if decode fails. */
    private fun computeLumaStats(jpeg: ByteArray?): Pair<Double, Int>? {
        if (jpeg == null || jpeg.isEmpty()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 64) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return null
            try {
                val w = bmp.width
                val h = bmp.height
                if (w <= 0 || h <= 0) return null
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                var sum = 0.0
                var maxL = 0
                for (p in pixels) {
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val luma = (0.299 * r + 0.587 * g + 0.114 * b).toInt()
                    sum += luma
                    if (luma > maxL) maxL = luma
                }
                Pair(sum / pixels.size, maxL)
            } finally {
                bmp.recycle()
            }
        } catch (_: Exception) { null }
    }

    private fun compressJpegOriented(ctx: Context, raw: ByteArray): ByteArray {
        return try {
            val exif = ExifInterface(ByteArrayInputStream(raw))
            val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val src = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return raw
            val m = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            }
            val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            val maxDim = maxOf(rotated.width, rotated.height)
            val scaled = if (maxDim > 1280) {
                val ratio = 1280f / maxDim
                Bitmap.createScaledBitmap(rotated, (rotated.width * ratio).toInt(), (rotated.height * ratio).toInt(), true)
            } else rotated
            val bos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 78, bos)
            bos.toByteArray()
        } catch (_: Exception) { raw }
    }

    // ==================== Audio ====================

    /**
     * Record a one-shot clip with a dedicated local MediaRecorder and local timeout.
     * Serialized by oneShotMutex; never gated on or killed by the background continuous loop flags.
     * Validates output (>4KB and duration >= 60% of requested) and retries up to 2 times on failure.
     */
    suspend fun recordOnce(ctx: Context, durationSec: Long): Pair<String, ByteArray>? {
        val dur = durationSec.coerceIn(3L, 120L)
        return oneShotMutex.withLock {
            withContext(Dispatchers.IO) {
                if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    return@withContext null
                }
                registerAudioGuard(ctx)
                cleanOldAudioFiles(ctx)
                val expectedMs = dur * 1000L
                var lastFailure = "unknown"
                for (attempt in 0..2) {
                    val result = recordOneClip(ctx, dur, expectedMs, isContinuous = false)
                    if (result.first != null) return@withContext result.first
                    lastFailure = result.second
                    if (attempt < 2) delay(nextAudioBackoffMs(attempt + 1))
                }
                android.util.Log.w("CaptureEngine", "recordOnce failed after retries: $lastFailure")
                null
            }
        }
    }

    /**
     * Single recording attempt. Local MediaRecorder + local timeout only.
     * Returns Pair(resultPairOrNull, failureReason).
     */
    private suspend fun recordOneClip(
        ctx: Context,
        seconds: Long,
        expectedMs: Long,
        isContinuous: Boolean
    ): Pair<Pair<String, ByteArray>?, String> {
        val dir = File(ctx.filesDir, "audio_ring").apply { mkdirs() }
        val outFile = File(dir, "rec_${System.currentTimeMillis()}_${if (isContinuous) "loop" else "once"}.m4a")
        // On ColorOS/realme we measured MIC(source=1) returning all-zero PCM (silenced=true),
        // while CAMCORDER(5) and VOICE_RECOGNITION(6) deliver real PCM. Prefer them and self-check early.
        val sources = intArrayOf(MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        var lastErr = "start_failed"
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager

        for (source in sources) {
            if (isContinuous && !continuousEnabled) return Pair(null, "loop_stopped")
            try { outFile.delete() } catch (_: Exception) {}
            var rec: MediaRecorder? = null
            var started = false
            var fullDurationReached = false
            var silencedAbort = false
            try {
                val r: MediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder()
                rec = r
                synchronized(audioLock) {
                    if (isContinuous) continuousRecorder = r else oneShotRecorder = r
                }
                r.setAudioSource(source)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(96000)
                r.setAudioSamplingRate(44100)
                r.setOutputFile(outFile.absolutePath)
                r.prepare()
                r.start()
                started = true
                synchronized(audioLock) {
                    if (isContinuous) continuousRecordingNow = true else oneShotActive = true
                    updateRecordingFlagLocked()
                }

                val totalMs = seconds * 1000L
                withTimeoutOrNull(totalMs + 12_000L) {
                    var elapsed = 0L
                    val epochAtStart = continuousEpoch.get()
                    while (elapsed < totalMs) {
                        if (isContinuous && (!continuousEnabled || continuousEpoch.get() != epochAtStart)) break
                        val step = minOf(300L, totalMs - elapsed)
                        delay(step)
                        elapsed += step
                        // After 1.5s warmup, ask Android if our recording client is being fed silence
                        if (elapsed >= 1500L) {
                            val silencedNow = try {
                                am.getActiveRecordingConfigurations().any { it.audioSource == source && it.isClientSilenced }
                            } catch (_: Exception) { false }
                            if (shouldSwitchSourceForSilence(elapsed, silencedNow)) {
                                silencedAbort = true
                                lastErr = "system_silenced_src_$source"
                                break
                            }
                        }
                    }
                    fullDurationReached = (!silencedAbort && elapsed >= totalMs)
                }
                if (!fullDurationReached && !silencedAbort) {
                    lastErr = if (isContinuous) "loop_interrupted_early" else "local_timeout"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastErr = "src${source}:" + e.javaClass.simpleName + ":" + e.message
                fullDurationReached = false
            } finally {
                if (started) {
                    try { rec?.stop() } catch (e: Exception) {
                        if (!silencedAbort) {
                            lastErr = "stop_failed:${e.message}"
                            fullDurationReached = false
                        }
                    }
                }
                try { rec?.release() } catch (_: Exception) {}
                synchronized(audioLock) {
                    if (isContinuous) {
                        if (continuousRecorder === rec) continuousRecorder = null
                        continuousRecordingNow = false
                    } else {
                        if (oneShotRecorder === rec) oneShotRecorder = null
                        oneShotActive = false
                    }
                    updateRecordingFlagLocked()
                }
            }

            if (silencedAbort) {
                android.util.Log.w("CaptureEngine", "source $source is silenced by system; trying next source")
                outFile.delete()
                if (isContinuous) break
                continue
            }

            if (fullDurationReached) {
                val durationCheck = mediaDurationMs(outFile)
                val ok = outFile.exists() && outFile.length() > 4096L &&
                    durationCheck > 0L && durationCheck >= (expectedMs * 0.6).toLong()
                if (ok) {
                    try {
                        val bytes = outFile.readBytes()
                        if (bytes.size > 4096) return Pair(Pair(outFile.name, bytes), "")
                    } catch (e: Exception) {
                        lastErr = "read_failed:${e.message}"
                    }
                } else {
                    lastErr = "invalid_clip src=$source size=${outFile.length()} durMs=$durationCheck expectedMs=$expectedMs"
                }
                outFile.delete()
            } else {
                outFile.delete()
            }
            if (isContinuous) break
            delay(400L)
        }
        return Pair(null, lastErr)
    }

    /** Pure decision helper for unit tests: switch audio source if silenced after warmup period. */
    fun shouldSwitchSourceForSilence(elapsedMs: Long, silenced: Boolean): Boolean =
        elapsedMs >= 1500L && silenced

    private fun mediaDurationMs(f: File): Long {
        if (!f.exists() || f.length() == 0L) return -1L
        var mmr: MediaMetadataRetriever? = null
        return try {
            mmr = MediaMetadataRetriever()
            mmr.setDataSource(f.absolutePath)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
        } catch (_: Exception) {
            -1L
        } finally {
            try { mmr?.release() } catch (_: Exception) {}
        }
    }

    /** Verify file exists, > 4KB and has a sane MediaMetadataRetriever duration. */
    fun isRecordingFileValid(f: File, expectedDurationMs: Long = 0L): Boolean {
        if (!f.exists() || f.length() <= 4096L) return false
        val durMs = mediaDurationMs(f)
        if (durMs <= 0L) return false
        return expectedDurationMs <= 0L || durMs >= (expectedDurationMs * 0.6).toLong()
    }

    private fun cleanOldAudioFiles(ctx: Context) {
        try {
            val dir = File(ctx.filesDir, "audio_ring")
            dir.listFiles()?.forEach {
                if (System.currentTimeMillis() - it.lastModified() > 30 * 60_000L) it.delete()
            }
        } catch (_: Exception) {}
    }

    /** Stop ONLY the background continuous loop recorder; never touches a one-shot recording. */
    fun stopContinuousLoop() {
        continuousEnabled = false
        continuousEpoch.incrementAndGet()
        val r = synchronized(audioLock) {
            val cur = continuousRecorder
            continuousRecorder = null
            continuousRecordingNow = false
            updateRecordingFlagLocked()
            cur
        }
        try { r?.stop() } catch (_: Exception) {}
        try { r?.release() } catch (_: Exception) {}
    }

    /** Explicit full stop (used by disarm / release). Prefer stopContinuousLoop() for non-guard housekeeping. */
    fun stopAllRecording() {
        stopContinuousLoop()
        val r = synchronized(audioLock) {
            val cur = oneShotRecorder
            oneShotRecorder = null
            oneShotActive = false
            updateRecordingFlagLocked()
            cur
        }
        try { r?.stop() } catch (_: Exception) {}
        try { r?.release() } catch (_: Exception) {}
    }

    /** Run a continuous rolling recorder loop (60s segments) until stopped, with 1s/3s/5s restart backoff. */
    suspend fun runContinuousLoop(ctx: Context, onSegmentReady: suspend (Pair<String, ByteArray>) -> Unit) {
        loopMutex.withLock {
            continuousEnabled = true
            val myToken = continuousEpoch.incrementAndGet()
            registerAudioGuard(ctx)
            var failures = 0
            try {
                while (continuousEnabled && continuousEpoch.get() == myToken && currentCoroutineContext().isActive) {
                    val (seg, err) = try {
                        recordOneClip(ctx, 60L, 60_000L, isContinuous = true)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Pair(null, e.message ?: "exception")
                    }
                    if (!continuousEnabled || continuousEpoch.get() != myToken) break
                    if (seg != null) {
                        failures = 0
                        try { onSegmentReady(seg) } catch (_: Exception) {}
                    } else {
                        failures += 1
                        delay(nextAudioBackoffMs(failures))
                    }
                }
            } finally {
                if (continuousEpoch.get() == myToken) stopContinuousLoop()
            }
        }
    }

    /** Pure JVM-testable black frame classifier. */
    fun isBlackImageStats(meanLuma: Double, maxLuma: Int): Boolean = meanLuma < 0.2 && maxLuma <= 2
}
