package com.neubofy.veto.ui.settings

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.neubofy.veto.ui.MainActivity

class AccountActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, com.neubofy.veto.family.ui.FamilyActivity::class.java))
        finish()
    }
}
