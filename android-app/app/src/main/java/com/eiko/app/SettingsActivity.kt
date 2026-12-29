package com.eiko.app

import androidx.appcompat.app.AppCompatActivity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import kotlin.math.roundToInt

/**
 * الجزء 2 — شاشة الإعدادات:
 * - حساسية كلمة التنبيه (حد السكون RMS): نفس القيمة التي تقرأها الخدمة
 *   من WakeWordService.silenceRms — أو المعايرة الذكية من Termux.
 * - الاستماع المستمر (بلا «يا إيكو»): مفتاح واحد — كل جملة تُقطّع بالسكون
 *   وتُسلّم للوكيل. عند التبديل تُعاد تشغيل خدمة كلمة التنبيه فوراً.
 * - (v4) نماذج الصوت المحلية: بطاقة تنزيل بنقرة داخل التطبيق.
 * - فاصل فحص التحديثات (ساعات): يُخزّن ويعيد جدولة WorkManager فوراً.
 * - إعدادات الوكيل (التأكيدات/المحروسة/الأسماء البديلة) تُوضَّح بأنها
 *   في termux/config.json — لا نكررها هنا حتى لا تنفصل الحقيقة عن الأمان.
 */
class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        applyThemeFromPrefs()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        wireDiveSettings()

        val sensitivityValue = findViewById<TextView>(R.id.wakeSensitivityValue)
        val sensitivitySlider = findViewById<Slider>(R.id.sliderWakeSensitivity)
        val frequencyValue = findViewById<TextView>(R.id.updateFrequencyValue)
        val frequencySlider = findViewById<Slider>(R.id.sliderUpdateFrequency)
        val continuousSwitch = findViewById<MaterialSwitch>(R.id.switchContinuousListen)

        // (v4) نماذج الصوت المحلية — تنزيل بنقرة داخل التطبيق
        wireModelButtons()

        // القيم الحالية — مقرّبة لخطوة المنزلق (قيمة معايَرة كسرية قد تهوي الخدمة)
        val currentSensitivity = WakeWordService.silenceRms(this).toFloat()
        val snapped = snapToStep(currentSensitivity, 250f, 3000f, 50f)
        sensitivitySlider.value = snapped
        sensitivityValue.text = getString(R.string.settings_wake_sensitivity) + ": " +
                snapped.toInt()

        // الاستماع المستمر: نفس ملف تفضيلات الخدمة (مفتاح واحد مضمون) —
        // التبديل يعيد تشغيل الخدمة (إن كانت تعمل) ليمسّ الوضع فوراً
        // ويعكس الإشعار النص الجديد؛ إطفاؤها يُكتشف داخل حلقتها أيضاً.
        continuousSwitch.isChecked = WakeWordService.continuousMode(this)
        continuousSwitch.setOnCheckedChangeListener { _, checked ->
            WakeWordService.setContinuousMode(this@SettingsActivity, checked)
            if (WakeWordService.active) {
                stopService(Intent(this@SettingsActivity, WakeWordService::class.java))
                WakeWordService.requestStart(this@SettingsActivity)
            }
        }

        val hours = UpdateScheduler.intervalHours(this)
        val hoursF = hours.toFloat().coerceIn(
            UpdateConfig.MIN_INTERVAL_HOURS.toFloat(), UpdateConfig.MAX_INTERVAL_HOURS.toFloat())
        frequencySlider.value = hoursF
        frequencyValue.text = hoursF.toInt().toString() + "h"

        // التغييرات تُحفظ فوراً — الحساسية عبر دالة الخدمة نفسها (مفتاح واحد مضمون)
        sensitivitySlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                sensitivityValue.text = getString(R.string.settings_wake_sensitivity) + ": " +
                        value.toInt()
                WakeWordService.setSilenceRms(this, value.toDouble())
            }
        }

        frequencySlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                val h = UpdateConfig.clampIntervalHours(value.toLong())
                frequencyValue.text = h.toString() + "h"
            }
        }
        frequencySlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                val h = UpdateConfig.clampIntervalHours(slider.value.toLong())
                UpdateScheduler.setInterval(this@SettingsActivity, h)
            }
        })
    }

    // ===================== Eiko-Dive 2.4 — الثيم والخيارات =====================

    private fun prefs() = getSharedPreferences("eiko_prefs", MODE_PRIVATE)

    private fun applyThemeFromPrefs() {
        when (prefs().getString("theme", "dark")) {
            "light" -> setTheme(R.style.Theme_Eiko_Light)
            "amoled" -> setTheme(R.style.Theme_Eiko_Amoled)
            "system" -> Unit
            else -> setTheme(R.style.Theme_Eiko_Dark)
        }
    }

    private fun wireDiveSettings() {
        val group = findViewById<android.widget.RadioGroup>(R.id.themeGroup)
        when (prefs().getString("theme", "dark")) {
            "light" -> group.check(R.id.themeLight)
            "amoled" -> group.check(R.id.themeAmoled)
            "system" -> group.check(R.id.themeSystem)
            else -> group.check(R.id.themeDark)
        }
        group.setOnCheckedChangeListener { _, checkedId ->
            val value = when (checkedId) {
                R.id.themeLight -> "light"
                R.id.themeAmoled -> "amoled"
                R.id.themeSystem -> "system"
                else -> "dark"
            }
            prefs().edit().putString("theme", value).apply()
            OverlayManager.applyTheme(this)
            Toast.makeText(this, R.string.theme_applied, Toast.LENGTH_SHORT).show()
        }
        bindSwitch(R.id.switchWakeWord, "wake_enabled") { WakeWordService.setEnabled(this, it) }
        bindSwitch(R.id.switchHandsFree, "hands_free") {
            DiveRuntime.handsFree = it; OverlayManager.setHandsFreeRing(it)
        }
        bindSwitch(R.id.switchBargeIn, "barge_in") { VoiceEngine.bargeInEnabled = it }
        bindSwitch(R.id.switchArabicTts, "arabic_tts") { VoiceEngine.arabicTtsEnabled = it }
        bindSwitch(R.id.switchRiskConfirm, "risk_confirm") { VoiceEngine.riskConfirmEnabled = it }
        bindSwitch(R.id.switchBlockPasswords, "block_passwords") { VoiceEngine.blockPasswords = it }
        bindSwitch(R.id.switchTouchInterrupt, "touch_interrupt") { VoiceEngine.touchInterrupt = it }
        bindSwitch(R.id.switchVolumePtt, "volume_ptt") { }
        val modelState = findViewById<TextView>(R.id.modelState)
        findViewById<Button>(R.id.btnImportModel).setOnClickListener { Haptics.tap(this); pickModelFile() }
        modelState.text = modelStateText()
        findViewById<Button>(R.id.btnPermissions).setOnClickListener {
            startActivity(Intent(this, PermissionsActivity::class.java))
        }
        findViewById<TextView>(R.id.aboutVersion).text =
            getString(R.string.version_label, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
    }

    private fun bindSwitch(id: Int, key: String, onChange: (Boolean) -> Unit) {
        val view = findViewById<MaterialSwitch>(id) ?: return
        view.isChecked = prefs().getBoolean(key, true)
        view.setOnCheckedChangeListener { _, checked ->
            prefs().edit().putBoolean(key, checked).apply()
            Haptics.tap(this); onChange(checked)
        }
    }

    private fun modelStateText(): String {
        val dir = java.io.File(getExternalFilesDir(null) ?: filesDir, "models")
        val gguf = dir.listFiles()?.firstOrNull { it.extension.equals("gguf", true) }
        return if (gguf == null) getString(R.string.model_missing)
        else getString(R.string.model_present, gguf.name, gguf.length() / (1024 * 1024))
    }

    /** اختيار ملف GGUF من التخزين المحلي (SAF) — يُنسخ داخل التطبيق ولا يغادر الهاتف */
    private fun pickModelFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/octet-stream", "model/gguf"))
        }
        startActivityForResult(intent, REQ_MODEL)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MODEL && resultCode == RESULT_OK) data?.data?.let { copyModel(it) }
    }

    private fun copyModel(uri: android.net.Uri) {
        thread {
            try {
                val dir = java.io.File(getExternalFilesDir(null) ?: filesDir, "models")
                dir.mkdirs()
                val name = queryDisplayName(uri) ?: "model.gguf"
                val target = java.io.File(dir, name)
                contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { input.copyTo(it) } }
                runOnUiThread {
                    findViewById<TextView>(R.id.modelState).text = modelStateText()
                    Toast.makeText(this, R.string.model_imported, Toast.LENGTH_LONG).show()
                    DeviceControlService.log("النموذج المحلي: استُورد ${target.name}")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, getString(R.string.model_import_failed, e.message), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun queryDisplayName(uri: android.net.Uri): String? = try {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    } catch (_: Exception) { null }

    companion object { private const val REQ_MODEL = 7101 }

    /** تثبيت قيمة على خطوة المنزلق داخل الحدود — قيم المعايرة الكسرية لا تكسر المنزلق */
    private fun snapToStep(value: Float, from: Float, to: Float, step: Float): Float {
        val clamped = value.coerceIn(from, to)
        val snapped = from + ((clamped - from) / step).roundToInt() * step
        return snapped.coerceIn(from, to)
    }

    // ================= (v4) نماذج الصوت المحلية — تنزيل داخل التطبيق =================

    /**
     * زرا التنزيل (كلمة التنبيه ~40MB + العربي ~318MB من alphacephei
     * — Vosk، رخصة Apache-2.0، بلا حساب ولا مفتاح). الحالة تحت الزر
     * تتحدث حرا أثناء التنزيل، وبعد النجاح تُعاد خدمة الاستماع تلقائياً
     * (إن كانت مفعلة) فتلتقط النموذج الجديد فوراً بلا إعادة تشغيل الهاتف.
     */
    private fun wireModelButtons() {
        val activity: SettingsActivity = this
        val wakeBtn = findViewById<Button>(R.id.btnDownloadWakeModel)
        val arBtn = findViewById<Button>(R.id.btnDownloadArModel)
        val wakeState = findViewById<TextView>(R.id.wakeModelState)
        val arState = findViewById<TextView>(R.id.arModelState)

        fun refresh() {
            val wakeOk = VoskModels.present(activity, VoskModels.Kind.WAKE)
            val arOk = VoskModels.present(activity, VoskModels.Kind.ARABIC)
            wakeState.text = activity.getString(
                if (wakeOk) R.string.settings_model_present else R.string.settings_model_absent)
            arState.text = activity.getString(
                if (arOk) R.string.settings_model_present else R.string.settings_model_absent)
            wakeBtn.isEnabled = !wakeOk
            arBtn.isEnabled = !arOk
        }
        refresh()

        fun startDownload(kind: VoskModels.Kind, btn: Button, state: TextView) {
            btn.isEnabled = false
            state.text = activity.getString(R.string.settings_model_downloading)
            Thread {
                val res = VoskModels.download(activity, kind) { pct, note ->
                    activity.runOnUiThread {
                        state.text = if (pct < 0) note
                            else activity.getString(R.string.settings_model_downloading) + " $pct٪"
                    }
                }
                activity.runOnUiThread {
                    res.fold(
                        onSuccess = { _ ->
                            state.text = activity.getString(R.string.settings_model_done)
                            refresh()
                            // الخدمة تعمل؟ أعدها لتلتقط النموذج فوراً
                            if (WakeWordService.isEnabled(activity)) {
                                activity.stopService(Intent(activity, WakeWordService::class.java))
                                WakeWordService.requestStart(activity)
                            }
                        },
                        onFailure = { e ->
                            state.text = activity.getString(R.string.settings_model_failed) +
                                    " — ${e.message}"
                            refresh()
                        })
                }
            }.also { it.name = "eiko-model-dl"; it.start() }
        }

        wakeBtn.setOnClickListener { startDownload(VoskModels.Kind.WAKE, wakeBtn, wakeState) }
        arBtn.setOnClickListener { startDownload(VoskModels.Kind.ARABIC, arBtn, arState) }
    }
}
