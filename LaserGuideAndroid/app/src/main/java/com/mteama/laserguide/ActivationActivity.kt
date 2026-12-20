package com.mteama.laserguide

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mteama.laserguide.databinding.ActivityActivationBinding

class ActivationActivity : AppCompatActivity() {

    private lateinit var binding: ActivityActivationBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep phone screen awake
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (SerialSystem.checkStartup(this)) {
            openMain()
            return
        }

        binding = ActivityActivationBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val hwid = SerialSystem.getHwid(this)
        binding.etHwid.setText(hwid)

        binding.btnCopyHwid.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("HWID", hwid))
            binding.btnCopyHwid.text = "✓"
            Toast.makeText(this, "تم نسخ HWID", Toast.LENGTH_SHORT).show()
            binding.btnCopyHwid.postDelayed({ binding.btnCopyHwid.text = "📋" }, 1200)
        }

        binding.btnActivate.setOnClickListener {
            val serial = binding.etSerial.text.toString().trim()
            if (serial.isEmpty()) {
                binding.tvStatus.text = "⚠ أدخل السيريال أولاً"
                binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_err))
                return@setOnClickListener
            }

            if (SerialSystem.verifySerial(this, serial)) {
                SerialSystem.saveSerial(this, serial)
                binding.tvStatus.text = "✓ تم التفعيل بنجاح"
                binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
                binding.btnActivate.isEnabled = false
                binding.btnActivate.text = "✓ تم التفعيل"
                binding.btnActivate.postDelayed({ openMain() }, 900)
            } else {
                binding.tvStatus.text = "✗ السيريال غير صحيح — تأكد إنه مطابق لجهازك"
                binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_err))
            }
        }
    }

    private fun openMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
