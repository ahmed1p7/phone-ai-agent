package com.phonebrain.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * الشاشة الرئيسية: زر تفعيل الخدمة + مؤشر الحالة + سجل العمليات.
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusText: TextView
    private lateinit var logText: TextView

    @Volatile private var checking = false

    private val refreshLoop: Runnable = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        logText = findViewById(R.id.logText)

        findViewById<Button>(R.id.btnEnable).setOnClickListener {
            // يفتح قائمة خدمات إمكانية الوصول في الهاتف لتفعيل «عقل الهاتف»
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btnCheck).setOnClickListener { refresh() }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshLoop)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshLoop)
    }

    /** فحص حالة الخادم المحلي وعرضها مع آخر السجلات */
    private fun refresh() {
        if (checking) return
        checking = true
        statusText.text = getString(R.string.checking)

        thread {
            var serviceOn = false
            var app = ""
            try {
                val conn = URL("http://127.0.0.1:8080/ping").openConnection() as HttpURLConnection
                conn.connectTimeout = 1500
                conn.readTimeout = 1500
                val code = conn.responseCode
                if (code == 200) {
                    val body = conn.inputStream.bufferedReader().readText()
                    val obj = JSONObject(body)
                    serviceOn = obj.optBoolean("service", false)
                    app = obj.optString("current_app", "")
                }
                conn.disconnect()
            } catch (e: Exception) {
                // الخادم غير متاح — سيعرض الوضع متوقف
            }

            val finalService = serviceOn
            val finalApp = app.ifEmpty { "غير معروف" }
            handler.post {
                statusText.text = when {
                    finalService -> getString(R.string.status_ok, finalApp)
                    else -> getString(R.string.status_off)
                }
                val logs = DeviceControlService.getLogs()
                logText.text = if (logs.isEmpty()) {
                    getString(R.string.no_logs)
                } else {
                    logs.takeLast(30).joinToString("\n")
                }
                checking = false
            }
        }
    }
}
