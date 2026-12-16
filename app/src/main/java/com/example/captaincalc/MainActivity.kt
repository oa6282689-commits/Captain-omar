package com.example.captaincalc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvAccessStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val prefs = getSharedPreferences("captain_prefs", Context.MODE_PRIVATE)

        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvAccessStatus = findViewById(R.id.tvAccessStatus)

        val btnOverlayPerm: Button = findViewById(R.id.btnOverlayPerm)
        val btnAccessPerm: Button = findViewById(R.id.btnAccessPerm)

        val etMinRate: EditText = findViewById(R.id.etMinRate)
        val etCommIndrive: EditText = findViewById(R.id.etCommIndrive)
        val etCommDidi: EditText = findViewById(R.id.etCommDidi)
        val etCommUber: EditText = findViewById(R.id.etCommUber)
        val etFuelPerKm: EditText = findViewById(R.id.etFuelPerKm)

        val btnSave: Button = findViewById(R.id.btnSave)
        val btnTestOverlay: Button = findViewById(R.id.btnTestOverlay)

        // تحميل القيم المحفوظة
        etMinRate.setText(prefs.getFloat("min_good_rate", 8.5f).toString())
        etCommIndrive.setText(prefs.getFloat("comm_indrive", 10f).toString())
        etCommDidi.setText(prefs.getFloat("comm_didi", 15f).toString())
        etCommUber.setText(prefs.getFloat("comm_uber", 20f).toString())
        etFuelPerKm.setText(prefs.getFloat("fuel_per_km", 0f).toString())

        btnOverlayPerm.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } else {
                Toast.makeText(this, "صلاحية الظهور فوق التطبيقات مفعّلة بالفعل", Toast.LENGTH_SHORT).show()
            }
        }

        btnAccessPerm.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnSave.setOnClickListener {
            val minRate = etMinRate.text.toString().toFloatOrNull() ?: 8.5f
            val commIndrive = etCommIndrive.text.toString().toFloatOrNull() ?: 10f
            val commDidi = etCommDidi.text.toString().toFloatOrNull() ?: 15f
            val commUber = etCommUber.text.toString().toFloatOrNull() ?: 20f
            val fuelPerKm = etFuelPerKm.text.toString().toFloatOrNull() ?: 0f

            prefs.edit()
                .putFloat("min_good_rate", minRate)
                .putFloat("comm_indrive", commIndrive)
                .putFloat("comm_didi", commDidi)
                .putFloat("comm_uber", commUber)
                .putFloat("fuel_per_km", fuelPerKm)
                .apply()

            Toast.makeText(this, "تم حفظ جميع الإعدادات بنجاح", Toast.LENGTH_SHORT).show()
        }

        btnTestOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "فعّل صلاحية الظهور فوق التطبيقات أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!isAccessibilityServiceEnabled()) {
                Toast.makeText(this, "فعّل خدمة قراءة الشاشة أولاً لتجربة البطاقة", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val testIntent = Intent(CaptainAccessibilityService.ACTION_SHOW_TEST_CARD).apply {
                setPackage(packageName)
            }
            sendBroadcast(testIntent)
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatus()
    }

    private fun updatePermissionStatus() {
        if (Settings.canDrawOverlays(this)) {
            tvOverlayStatus.text = "• الظهور فوق التطبيقات: مفعّل ✅"
            tvOverlayStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            tvOverlayStatus.text = "• الظهور فوق التطبيقات: غير مفعّل ❌"
            tvOverlayStatus.setTextColor(ContextCompat.getColor(this, R.color.status_bad))
        }

        if (isAccessibilityServiceEnabled()) {
            tvAccessStatus.text = "• خدمة قراءة الشاشة: مفعّلة ✅"
            tvAccessStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            tvAccessStatus.text = "• خدمة قراءة الشاشة: غير مفعّلة ❌"
            tvAccessStatus.setTextColor(ContextCompat.getColor(this, R.color.status_bad))
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expectedComponent = ComponentName(this, CaptainAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val colonSplitter = TextUtils.SimpleStringSplitter(':')
        colonSplitter.setString(enabledServices)
        while (colonSplitter.hasNext()) {
            val componentName = colonSplitter.next()
            val enabledComponent = ComponentName.unflattenFromString(componentName)
            if (enabledComponent != null && enabledComponent == expectedComponent) {
                return true
            }
        }
        return false
    }
}
