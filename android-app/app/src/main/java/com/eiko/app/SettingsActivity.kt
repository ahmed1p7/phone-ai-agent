package com.eiko.app

import androidx.appcompat.app.AppCompatActivity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import kotlin.math.roundToInt

/**
 * الجزء 2 — شاشة الإعدادات:
 * - حساسية كلمة التنبيه (حد السكون RMS): نفس القيمة التي تقرأها الخدمة
 *   من WakeWordService.silenceRms — أو المعايرة الذكية من Termux.
 * - الاستماع المستمر (بلا «يا إيكو»): مفتاح واحد — كل جملة تُقطّع بالسكون
 *   وتُسلَّم صوتاً للوكيل (المشكلة 2). عند التبديل تُعاد تشغيل خدمة كلمة
 *   التنبيه فوراً: الحلقة تقرأ الوضع من جديد ويعكس الإشعار نصه.
 * - فاصل فحص التحديثات (ساعات): يخزَّن ويعيد جدولة WorkManager فوراً.
 * - إعدادات الوكيل (التأكيدات/المحروسة/الأسماء البديلة) تُوضَّح بأنها
 *   في termux/config.json — لا نكررها هنا حتى لا تنفصل الحقيقة عن الأمان.
 */
class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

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
