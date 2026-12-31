package com.neubofy.veto.family.ui

import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.neubofy.veto.family.lock.LockController

/** Supports AOSP OOBE QR Device Owner provisioning callbacks when ROM enables standard ManagedProvisioning. */
class ProvisioningActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent?.action) {
            DevicePolicyManager.ACTION_GET_PROVISIONING_MODE -> {
                val allowed = intent.getIntArrayExtra(DevicePolicyManager.EXTRA_PROVISIONING_ALLOWED_PROVISIONING_MODES)
                val chosen = if (allowed == null || allowed.contains(DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE))
                    DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE else allowed.firstOrNull() ?: DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE
                val res = Intent().apply {
                    putExtra(DevicePolicyManager.EXTRA_PROVISIONING_MODE, chosen)
                }
                setResult(RESULT_OK, res)
                finish()
            }
            DevicePolicyManager.ACTION_ADMIN_POLICY_COMPLIANCE -> {
                LockController.applyBaseAntiTamper(applicationContext)
                com.neubofy.veto.family.service.FamilyLinkService.start(applicationContext)
                setResult(RESULT_OK)
                finish()
            }
            else -> {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
    }
}
