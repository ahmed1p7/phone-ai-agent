package com.eiko.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * الشاشة الرئيسية لإيكو:
 *  - زر تفعيل خدمة التحكم (إمكانية الوصول = اليد والشجرة)
 *  - زر تفعيل التقاط الشاشة (MediaProjection = العين الاحتياطية)
 *  - مؤشر الحالة يتحدث تلقائياً + سجل آخر العمليات
 *  - فحص التحديثات: فحص صامت عند الفتح + فحص دوري كل 6 ساعات + زر يدوي
 *  - الوحدة 0: عرض «رمز الإقران» لنسخه إلى Termux (python eiko.py --pair-token)
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var versionText: TextView
    private lateinit var tokenText: TextView

    @Volatile private var checking = false
    @Volatile private var updateChecking = false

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
        versionText = findViewById(R.id.versionText)
        tokenText = findViewById(R.id.tokenText)

        // الوحدة 0: عرض رمز الإقران (يولَّد مرة واحدة عند أول تشغيل)
        val token = AuthToken.get(this)
        tokenText.text = token

        findViewById<Button>(R.id.btnCopyToken).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Eiko pairing token", token))
            Toast.makeText(this, R.string.token_copied, Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnEnable).setOnClickListener {
            // يفتح قائمة خدمات إمكانية الوصول في الهاتف لتفعيل «إيكو»
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnCapture).setOnClickListener {
            requestScreenCapturePermission()
        }

        findViewById<Button>(R.id.btnCheck).setOnClickListener { refresh() }

        findViewById<Button>(R.id.btnUpdate).setOnClickListener { checkForUpdates(true) }

        // رقم النسخة المعروضة على الشاشة
        versionText.text = getString(R.string.version_label, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)

        // إذن الإشعارات (أندرويد 13+) حتى تظهر إشعارات خدمة التقاط الشاشة
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        // فحص دوري للتحديثات (كل 6 ساعات) + فحص صامت الآن
        UpdateScheduler.schedule(this)
        checkForUpdates(false)

        refresh()
    }

    /**
     * فحص التحديثات.
     * @param manual true = ضغط المستخدم على الزر (نعرض رسالة النتيجة)
     */
    private fun checkForUpdates(manual: Boolean) {
        if (updateChecking) return
        updateChecking = true
        if (manual) Toast.makeText(this, R.string.update_checking, Toast.LENGTH_SHORT).show()

        UpdateChecker.check(force = manual) { result ->
            handler.post {
                result.onSuccess { info ->
                    updateChecking = false
                    if (info == null) {
                        if (manual) Toast.makeText(this, R.string.update_none, Toast.LENGTH_SHORT).show()
                    } else {
                        // إشعار «يتوفر تحديث» + فتح الشاشة فوراً إذا الفحص يدوي
                        UpdateNotifier.show(this, info)
                        if (manual) startActivity(UpdateActivity.intent(this, info))
                    }
                }
                result.onFailure {
                    updateChecking = false
                    if (manual) Toast.makeText(this, R.string.update_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * طلب إذن التقاط الشاشة (مرة واحدة):
     * نافذة النظام ← إن وافق المستخدم تبدأ ScreenCaptureService وتظل جاهزة.
     */
    private fun requestScreenCapturePermission() {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    @Deprecated("الواجهة القديمة تكفي لأن النشاط مبني على Activity لا AppCompatActivity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                ScreenCaptureService.requestStart(this, resultCode, data)
                Toast.makeText(this, "بدأت خدمة التقاط الشاشة — جارية التهيئة", Toast.LENGTH_SHORT).show()
                DeviceControlService.log("وافق المستخدم على إذن التقاط الشاشة")
            } else {
                Toast.makeText(this, "بدون إذن الالتقاط سيبقى إيكو على شجرة العناصر فقط", Toast.LENGTH_SHORT).show()
            }
        }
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
            var captureOn = false
            var app = ""
            var authMismatch = false
            try {
                val conn = URL("http://127.0.0.1:8080/ping").openConnection() as HttpURLConnection
                conn.connectTimeout = 1500
                conn.readTimeout = 1500
                // الوحدة 0: فحص الحالة من داخل التطبيق نفسه يمر عبر بوابة الرمز أيضاً
                conn.setRequestProperty(AuthToken.HEADER, AuthToken.get(this))
                val code = conn.responseCode
                if (code == 200) {
                    val body = conn.inputStream.bufferedReader().readText()
                    val obj = JSONObject(body)
                    serviceOn = obj.optBoolean("service", false)
                    captureOn = obj.optBoolean("screen_capture", false)
                    app = obj.optString("current_app", "")
                } else if (code == 401) {
                    authMismatch = true
                }
                conn.disconnect()
            } catch (e: Exception) {
                // الخادم غير متاح — سيعرض الوضع متوقف
            }

            val finalService = serviceOn
            val finalCapture = captureOn
            val finalApp = app.ifEmpty { "غير معروف" }
            handler.post {
                statusText.text = when {
                    authMismatch -> getString(R.string.token_mismatch)
                    finalService -> getString(R.string.status_ok, finalApp) + " " +
                            getString(if (finalCapture) R.string.capture_on else R.string.capture_off)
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

    companion object {
        const val REQUEST_CAPTURE = 1001
    }
}
