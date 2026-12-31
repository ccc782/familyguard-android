package com.neubofy.veto.family.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

/**
 * 扫一扫页面：直接调用开源 ZXing Android Embedded 原生扫码界面，
 * 自带取景框、激光扫描线、自动对焦与手电筒开关，支持 QR 及一维条码，不依赖 GMS。
 * 返回契约保持兼容：RESULT_OK + Intent extra "qr_text"。
 */
class QrScanActivity : AppCompatActivity() {

    private val zxingLauncher = registerForActivityResult(ScanContract()) { result ->
        val text = result?.contents
        if (!text.isNullOrBlank()) {
            setResult(RESULT_OK, Intent().putExtra("qr_text", text))
        } else {
            setResult(RESULT_CANCELED)
        }
        finish()
    }

    private val camPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchZxing() else {
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchZxing()
        } else {
            camPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchZxing() {
        val opts = ScanOptions().apply {
            // 默认空格式列表即支持所有条码格式（QR、一维码等）
            setPrompt("对准家人的邀请二维码，识别后自动返回")
            setCameraId(0)
            setBeepEnabled(false)
            setBarcodeImageEnabled(false)
            setTorchEnabled(false)
        }
        try {
            zxingLauncher.launch(opts)
        } catch (e: Exception) {
            setResult(RESULT_CANCELED)
            finish()
        }
    }
}
