package com.neubofy.veto.family.ui

import android.content.Context
import android.content.Intent

object FamilyActivityLauncher {
    fun open(context: Context) {
        val intent = Intent(context, FamilyActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
