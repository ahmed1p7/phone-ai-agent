package com.eiko.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Eiko-Dive 3.4 — شاشة «الجاهزية» لبقاء الخدمة على Samsung One UI:
 * أربع خطوات إلزامية على A54 بأزرار انتقال مباشر وفحص استثناء البطارية:
 *   1) «تطبيقات لا تنام أبداً» ← أضف إيكو (الأهم على One UI)
 *   2) بطارية التطبيق: غير مقيد
 *   3) تأكد أنه ليس في «تطبيقات النوم العميق»
 *   4) السماح بالنشاط في الخلفية
 * لا يمكن لأي تطبيق تعديل هذه الإعدادات برمجياً (سياسة سامسونج) — نفتح
 * الشاشة الصحيحة ونتحقق مما يمكن التحقق منه.
 */
class ReadinessActivity : AppCompatActivity() {
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        applyThemeFromPrefs()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_readiness)
        statusText = findViewById(R.id.readinessStatus)
        findViewById<Button>(R.id.btnNeverSleep).setOnClickListener {
            Haptics.tap(this)
            open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        findViewById<Button>(R.id.btnAppDetails).setOnClickListener {
            Haptics.tap(this)
            open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        findViewById<Button>(R.id.btnRequestIgnore).setOnClickListener {
            Haptics.tap(this)
            @Suppress("DEPRECATION")
            open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))
        }
        findViewById<Button>(R.id.btnReadinessDone).setOnClickListener {
            Haptics.success(this)
            getSharedPreferences("eiko_prefs", MODE_PRIVATE)
                .edit().putBoolean("setup_done", true).apply()
            finish()
        }
    }

    override fun onResume() { super.onResume(); refreshStatus() }

    private fun applyThemeFromPrefs() {
        when (getSharedPreferences("eiko_prefs", MODE_PRIVATE).getString("theme", "dark")) {
            "light" -> setTheme(R.style.Theme_Eiko_Light)
            "amoled" -> setTheme(R.style.Theme_Eiko_Amoled)
            "system" -> Unit
            else -> setTheme(R.style.Theme_Eiko_Dark)
        }
    }

    private fun refreshStatus() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val exempt = pm.isIgnoringBatteryOptimizations(packageName)
        statusText.text = getString(if (exempt) R.string.readiness_battery_ok else R.string.readiness_battery_missing)
        statusText.setTextColor(getColor(if (exempt) R.color.dive_success else R.color.dive_danger))
    }

    private fun open(intent: Intent) {
        try { startActivity(intent) }
        catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")))
            } catch (_: Exception) {}
        }
    }
}
