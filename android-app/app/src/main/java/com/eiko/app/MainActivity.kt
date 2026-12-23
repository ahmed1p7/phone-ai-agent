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
import java.io.File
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

        // M3 — كلمة التنبيه: تفعيل/إيقاف + استيراد نموذج Vosk
        findViewById<Button>(R.id.btnWake).setOnClickListener { toggleWake() }
        findViewById<Button>(R.id.btnWakeModel).setOnClickListener { importWakeModel() }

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
        when (requestCode) {
            REQUEST_CAPTURE -> {
                if (resultCode == RESULT_OK && data != null) {
                    ScreenCaptureService.requestStart(this, resultCode, data)
                    Toast.makeText(this, "بدأت خدمة التقاط الشاشة — جارية التهيئة", Toast.LENGTH_SHORT).show()
                    DeviceControlService.log("وافق المستخدم على إذن التقاط الشاشة")
                } else {
                    Toast.makeText(this, "بدون إذن الالتقاط سيبقى إيكو على شجرة العناصر فقط", Toast.LENGTH_SHORT).show()
                }
            }
            REQ_WAKE_MODEL -> {
                if (resultCode == RESULT_OK && data != null && data.data != null) {
                    Thread { unzipWakeModel(data.data!!) }.start()
                }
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
            var conn: HttpURLConnection? = null
            try {
                conn = URL("http://127.0.0.1:8080/ping").openConnection() as HttpURLConnection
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
            } catch (e: Exception) {
                // الخادم غير متاح — سيعرض الوضع متوقف
            } finally {
                // إصلاح تسريب اتصال: disconnect() في كل المسارات (كان غائباً عند الخطأ)
                conn?.disconnect()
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

    /**
     * M3 — تفعيل/إيقاف خدمة كلمة التنبيه «يا إيكو».
     * تتطلب صلاحية الميكروفون — يطلبها النظام مرة واحدة فقط.
     */
    private fun toggleWake() {
        if (WakeWordService.active) {
            WakeWordService.requestStop(this)
            Toast.makeText(this, R.string.wake_stopped, Toast.LENGTH_SHORT).show()
            return
        }
        if (!WakeAudioPermission.granted(this)) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC)
            Toast.makeText(this, R.string.wake_permission_needed, Toast.LENGTH_SHORT).show()
            return
        }
        if (WakeWordService.modelDir(this) == null) {
            Toast.makeText(this, R.string.wake_model_missing, Toast.LENGTH_LONG).show()
            return
        }
        WakeWordService.setEnabled(this, true)
        try {
            WakeWordService.requestStart(this)
            Toast.makeText(this, R.string.wake_started, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, R.string.wake_start_failed, Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && grantResults.firstOrNull() ==
                android.content.pm.PackageManager.PERMISSION_GRANTED &&
            WakeWordService.modelDir(this) != null) {
            try {
                WakeWordService.setEnabled(this, true)
                WakeWordService.requestStart(this)
                Toast.makeText(this, R.string.wake_started, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, R.string.wake_start_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * M3 — استيراد نموذج Vosk (ملف ZIP): يُفك إلى wake-model بجوار ملفات التطبيق.
     * مثال: vosk-model-small-en-us-0.15.zip من alphacephei.com/vosk/models
     */
    private fun importWakeModel() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
        }
        @Suppress("DEPRECATION")
        startActivityForResult(Intent.createChooser(intent, getString(R.string.btn_wake_model)), REQ_WAKE_MODEL)
    }

    /** فك ضغط نموذج كلمة التنبيه (حماية من zip-slip — مسارات نسبية فقط) */
    private fun unzipWakeModel(uri: android.net.Uri) {
        try {
            val outDir = File(getExternalFilesDir(null) ?: filesDir, "wake-model")
            if (outDir.exists()) outDir.deleteRecursively()
            outDir.mkdirs()
            contentResolver.openInputStream(uri)!!.use { input ->
                java.util.zip.ZipInputStream(input).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        val name = entry.name
                        if (name.contains("..") || name.startsWith("/")) { zip.closeEntry(); entry = zip.nextEntry; continue }
                        val target = File(outDir, name)
                        if (entry.isDirectory) {
                            target.mkdirs()
                        } else {
                            target.parentFile?.mkdirs()
                            target.outputStream().use { zip.copyTo(it) }
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            }
            // بعض الأرشيفات تحوّل نموذجاً بداخل مجلد واحد — نرفعه للسطح
            normalizeWakeModelDir(outDir)
            handler.post {
                Toast.makeText(this, R.string.wake_model_imported, Toast.LENGTH_LONG).show()
                DeviceControlService.log("كلمة التنبيه: استُورد النموذج ✓")
            }
        } catch (e: Exception) {
            handler.post {
                Toast.makeText(this, R.string.wake_model_failed, Toast.LENGTH_LONG).show()
                DeviceControlService.log("كلمة التنبيه: فشل استيراد النموذج — ${e.message}")
            }
        }
    }

    /** إن كان النموذج داخل مجلد فرعي واحد (vosk-model-small-…/…) نرفع محتواه سطحاً */
    private fun normalizeWakeModelDir(root: File) {
        if (File(root, "conf").exists()) return
        val children = root.listFiles() ?: return
        if (children.size == 1 && children[0].isDirectory && File(children[0], "conf").exists()) {
            val inner = children[0]
            inner.listFiles()?.forEach { it.renameTo(File(root, it.name)) }
            inner.delete()
        }
    }

    companion object {
        const val REQUEST_CAPTURE = 1001
        const val REQ_MIC = 1002
        const val REQ_WAKE_MODEL = 1003
    }
}
