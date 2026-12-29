package com.eiko.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * M3 — خدمة كلمة التنبيه داخل تطبيق إيكو (خدمة أمامية من نوع microphone):
 *
 * التدفق: تسمع «يا إيكو» (نموذج Vosk محلي بقائمة كلمات) → نغمة تأكيد →
 * تسجيل الأمر (حتى 8 ثوان، يتوقف بعد 1.5 ثانية سكون) → تسليمه لوكيل Termux
 * عبر POST http://127.0.0.1:8090/wake-command برمز الإقران (نقطة النهاية الموحدة للجسر M2/M3).
 *
 * الوحدة 1 — إصلاح جذر «سمع كلمة التنبيه لكن الوكيل غير متصل»: التسليم يمر
 * ببوابة صحة GET /health (بلا رمز، 500ms → 1s → 2s) ثم رمز طازج يُقرأ عند
 * كل POST، وإعادة إرسال كل 3 ثوان حتى 30 ثانية، وفشل مصنَّف (ميت/401/404/5xx)
 * بإشعار سبب محدد وزرّي [إعادة إرسال الأمر][تشغيل الوكيل] — القرارات النقية
 * كلها في BridgeClient (مختبرة بلا شبكة)، هذه الخدمة تنفّذ فقط.
 *
 * البوابات:
 *  - البطارية أقل من 15% → توقّف مؤقت عن الاستماع (استئناف تلقائي).
 *  - أثناء مكالمة هاتفية → توقّف مؤقت (لا يسمع مكالمتك).
 *
 * نموذج Vosk (Apache-2.0، بلا حساب ولا مفتاح): ضع مجلد نموذج صغير (مثل
 * vosk-model-small-en-us-0.15) في Android/data/com.eiko.app/files/wake-model/
 * — أو استورده بضغطة زر من الشاشة الرئيسية.
 *
 * بورصبين (Porcupine) بديل أدق لكنه يحتاج حساب Picovoice + مفتاح AccessKey —
 * اتركه اختيارياً (انظر README): Vosk الافتراضي بلا أي أسرار.
 *
 * ملاحظة أندرويد 14: نوع microphone خدمة أمامية لا يُسمح ببدئه من BOOT_COMPLETED
 * مباشرة — لذا نبدأه من خدمة إمكانية الوصول (تربطها تلقائياً بعد الإقلاع)،
 * وإن رفض النظام: إشعار بأمر فتح التطبيق (ضغطة واحدة تفعّل الخدمة).
 */
class WakeWordService : Service() {

    companion object {
        const val CHANNEL_ID = "eiko_wake"
        const val NOTIFICATION_ID = 3
        const val ACTION_STOP = "com.eiko.app.action.WAKE_STOP"
        const val ACTION_RETRY_COMMAND = "com.eiko.app.action.WAKE_RETRY_COMMAND"
        const val TERMUX_COMMAND_URL = BridgeClient.COMMAND_URL

        private const val PREFS = "eiko_prefs"
        private const val KEY_ENABLED = "wake_enabled"
        private const val KEY_PHRASES = "wake_phrases"
        private const val KEY_SILENCE_RMS = "wake_silence_rms"

        // الاستماع المستمر (بلا كلمة تنبيه) — المفتاح عمّان لشاشة الإعدادات
        private const val KEY_CONTINUOUS = "wake_continuous"

        // الجزء 2 — مفتاحا التخزين علنان لشاشة الإعدادات (نفس المكان الذي تقرأه الخدمة)
        const val PREFS_NAME = PREFS
        const val KEY_SILENCE_NAME = KEY_SILENCE_RMS
        const val KEY_CONTINUOUS_NAME = KEY_CONTINUOUS

        private const val DEFAULT_PHRASES = "eiko,echo,eko,yeko"
        private const val DEFAULT_SILENCE_RMS = 700.0
        private const val BATTERY_MIN = 15

        const val MAX_COMMAND_MS = 8000
        const val SILENCE_STOP_MS = 1500
        const val MIN_COMMAND_MS = 400
        const val SAMPLE_RATE = 16000
        /** (v4) سقف الجملة في الوضع المستمر — خطاب متصل (راديو) يُقطّع عند ١٠ ثوان */
        const val MAX_CONTINUOUS_MS = 10000L

        @Volatile var current: WakeWordService? = null

        val active: Boolean get() = current != null && current!!.isRunning

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)

        fun setEnabled(context: Context, value: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, value).apply()
        }

        /** الاستماع المستمر بلا كلمة تنبيه — كل جملة تُقطّع بالسكون وتُسلّم صوتاً للوكيل */
        fun continuousMode(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_CONTINUOUS, false)

        fun setContinuousMode(context: Context, value: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_CONTINUOUS, value).apply()
        }

        fun phrases(context: Context): List<String> =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_PHRASES, DEFAULT_PHRASES)!!
                .split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }

        /** موقع نموذج Vosk: مجلد wake-model بجوار ملفات التطبيق */
        fun modelDir(context: Context): File? {
            for (base in listOf(context.getExternalFilesDir(null), context.filesDir)) {
                if (base == null) continue
                val d = File(base, "wake-model")
                if (d.isDirectory && File(d, "conf").exists()) return d
            }
            return null
        }

        /** (v4) النموذج العربي المحلي — يفك أوامرك داخل الجهاز بلا أي سيرفر */
        fun arabicDir(context: Context): File? =
            VoskModels.dir(context, VoskModels.Kind.ARABIC)

        /** حالة فورية لكل المسارات (/ping و /wake و --wake-test) */
        fun statusJson(context: Context): JSONObject {
            val battery = batteryPct(context)
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val onCall = am.mode == AudioManager.MODE_IN_CALL ||
                    am.mode == AudioManager.MODE_IN_COMMUNICATION
            val srv = current
            return JSONObject()
                .put("running", srv?.isRunning ?: false)
                .put("engine", "vosk")
                .put("continuous", continuousMode(context))
                .put("model_ok", modelDir(context) != null)
                .put("model_path", modelDir(context)?.absolutePath ?: "")
                .put("ar_model", arabicDir(context) != null)
                .put("ar_model_path", arabicDir(context)?.absolutePath ?: "")
                .put("phrases", JSONArray(phrases(context)))
                .put("enabled_pref", isEnabled(context))
                .put("hits", srv?.hits?.get() ?: 0)
                .put("commands_sent", srv?.commandsSent?.get() ?: 0)
                .put("battery_pct", battery)
                .put("battery_low", battery != null && battery < BATTERY_MIN)
                .put("termux_session", MicOwner.termuxSession)
                .put("paused_reason",
                    when {
                        MicOwner.termuxSession -> "termux_session"
                        srv?.isRunning != true -> ""
                        battery != null && battery < BATTERY_MIN -> "battery_low"
                        onCall -> "phone_call"
                        else -> ""
                    })
                .put("silence_rms", silenceRms(context))
                .put("last_error", srv?.lastError ?: "")
        }

        fun batteryPct(context: Context): Int? = try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (pct in 0..100) pct else null
        } catch (_: Exception) {
            null
        }

        fun silenceRms(context: Context): Double =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getFloat(KEY_SILENCE_RMS, DEFAULT_SILENCE_RMS.toFloat()).toDouble()

        /** الجزء 2 — ضبط حد السكون من شاشة الإعدادات (دالة واحدة لتطابق المفاتيح) */
        fun setSilenceRms(context: Context, value: Double) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putFloat(KEY_SILENCE_RMS, value.toFloat()).apply()
        }

        /**
         * بدء الخدمة (من الشاشة أو من خدمة إمكانية الوصول بعد الإقلاع).
         * بوابة الصلاحية أولاً (إصلاح انهيار أندرويد 14): startForeground بنوع
         * microphone بلا صلاحية RECORD_AUDIO يرمي SecurityException ويطيح
         * بالعملية — فلا نبدأ الخدمة أصلاً إن لم تُمنح الصلاحية، ونرجع السبب.
         */
        fun requestStart(context: Context): Boolean {
            if (!WakeAudioPermission.granted(context)) {
                DeviceControlService.log(
                    "كلمة التنبيه: صلاحية الميكروفون غير ممنوحة — افتح التطبيق واضغط زر التفعيل")
                return false
            }
            val intent = Intent(context, WakeWordService::class.java)
            context.startForegroundService(intent)
            return true
        }

        fun requestStop(context: Context) {
            context.stopService(Intent(context, WakeWordService::class.java))
            setEnabled(context, false)
        }
    }

    @Volatile var isRunning = false
        private set
    var lastError = ""
        private set

    val hits = AtomicInteger(0)
    val commandsSent = AtomicInteger(0)

    // الوحدة 1 — آخر أمر لم يُسلَّم (لزر «إعادة إرسال الأمر» في إشعار الفشل)
    @Volatile private var lastCommandText: String? = null
    @Volatile private var lastCommandWav: ByteArray? = null
    @Volatile private var delivering = false

    /** رمز الإقران طازج دائماً: يُقرأ من SharedPreferences لحظة كل POST (لا نسخة onCreate) */
    internal val tokenHolder = BridgeClient.TokenHolder { AuthToken.get(this) }
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private var wakeThread: Thread? = null
    @Volatile private var stopFlag = false
    private val mainHandler = Handler(Looper.getMainLooper())

    // (v4) تهدئة الميكروفون بعد تسليم جملة — لا يسمع صدى نطق الوكيل نتيجته
    @Volatile private var micCooldownUntilMs = 0L

    // (v4) النموذج العربي المحلي — يُحمّل مرة في الخلفية عند بدء الخدمة
    // (ثقيل: ~318MB من الذاكرة المؤقتة) ويُشارك بين كل المتعرفات، ويُغلق في onDestroy.
    @Volatile private var arModel: Model? = null
    @Volatile private var arModelError: String = ""
    private var arModelLoader: Thread? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        current = this
        // إصلاح انهيار أندرويد 14: فحص الصلاحية قبل أي startForeground —
        // startForeground بنوع microphone بلا RECORD_AUDIO يرمي SecurityException.
        // كل مسارات البدء تفحص الصلاحية قبل استدعاء requestStart، وهذه الطبقة
        // الثانية تحمي من حالة نادرة: سحب الإذن من الإعدادات أثناء بدء الخدمة.
        if (ACTION_STOP != intent?.action && !WakeAudioPermission.granted(this)) {
            lastError = "صلاحية الميكروفون غير ممنوحة"
            DeviceControlService.log("كلمة التنبيه: صلاحية الميكروفون غير ممنوحة — افتح التطبيق واضغط زر التفعيل")
            try { stopSelf() } catch (_: Exception) {}
            return START_NOT_STICKY
        }
        try {
            startForegroundWithNotification()
        } catch (e: SecurityException) {
            // رفض النظام بنوع microphone رغم الفحص (سباق سحب الإذن) — نتوقف بأمان
            lastError = "رفض النظام خدمة الميكروفون: ${e.message}"
            DeviceControlService.log("كلمة التنبيه: رفض النظام بدء الخدمة — ${e.message}")
            try { stopSelf() } catch (_: Exception) {}
            return START_NOT_STICKY
        }
        if (ACTION_STOP == intent?.action) {
            stopSelf()
            return START_NOT_STICKY
        }
        // الوحدة 1 — زر «إعادة إرسال الأمر» من إشعار فشل التسليم
        if (ACTION_RETRY_COMMAND == intent?.action) {
            WakeNotifier.cancel(this)
            retryLastCommand()
            return START_STICKY
        }
        registerTokenListener()
        if (wakeThread == null || wakeThread?.isAlive != true) {
            stopFlag = false
            wakeThread = Thread { wakeLoop() }.also { it.start() }
        }
        // (v4) حمّل النموذج العربي في الخلفية فوراً — أول كلمة تنبيه
        // تجد الأوامر العربية جاهزة (المتعرف الصوتي للنظام مجرد احتياط بعد الآن)
        ensureArabicModelAsync()
        return START_STICKY
    }

    /**
     * نوم قابل للمقاطعة بإشارة التوقف — حلقة الاستماع كانت تنام حتى 30 ثانية
     * (بطارية منخفضة) متجاهلةً stopFlag فتتأخر إيقاف الخدمة وإغلاق الميكروفون.
     */
    private fun stopAwareSleep(ms: Long) {
        var left = ms
        while (left > 0 && !stopFlag) {
            val slice = if (left > 250) 250 else left
            SystemClock.sleep(slice)
            left -= slice
        }
    }

    override fun onDestroy() {
        stopFlag = true
        current = null
        isRunning = false
        // (v4) حرر النموذج العربي — ذاكرة كبيرة تُعاد للنظام فوراً
        try { arModel?.close() } catch (_: Exception) {}
        arModel = null
        // فك مستمع الرمز (الوحدة 1) — لا تسريبه مع إعادة تشغيل الخدمة
        prefsListener?.let { l ->
            try {
                getSharedPreferences(AuthToken.PREFS_NAME, Context.MODE_PRIVATE)
                    .unregisterOnSharedPreferenceChangeListener(l)
            } catch (_: Exception) {}
            prefsListener = null
        }
        DeviceControlService.log("أُوقفت خدمة كلمة التنبيه")
        super.onDestroy()
    }

    // ================= حلقة الاستماع لكلمة التنبيه =================

    private fun wakeLoop() {
        var model: Model? = null
        var recognizer: Recognizer? = null
        var lastModelAttempt = 0L

        while (!stopFlag) {
            // الاستماع المستمر (بلا كلمة تنبيه): يُفحص كل دورة — يكفي إطفاء/تشغيل
            // المفتاح من الإعدادات (والخدمة تعاد هناك أيضاً كتغذية فورية). دورة
            // الاستماع المستمر تخرج وحدها عند إطفاء الوضع فتُكمل بكلمة التنبيه.
            if (continuousMode(this)) {
                // (v4) مع نموذج عربي محلي: الاستماع المستمر يفك الكلام داخل
                // الجهاز ويسلّم نصاً (لا صوتاً يفكه الوكيل بلا إنترنت)
                if (VoskModels.present(this, VoskModels.Kind.ARABIC)) {
                    continuousVoskLoop()
                } else {
                    continuousListenLoop()
                }
                if (stopFlag) break
                continue
            }
            val dir = modelDir(this)
            if (dir == null) {
                // (v4) لا نموذج إنجليزي لكلمة التنبيه — لكن النموذج العربي
                // موجود؟ نستمع به حراً ونطابق «يا إيكو» نصياً (ArabicVoice).
                if (VoskModels.present(this, VoskModels.Kind.ARABIC)) {
                    arabicWakeLoop()
                    continue
                }
                lastError = "نموذج كلمة التنبيه غير موجود (wake-model) — نزّل نموذجي الصوت من الإعدادات"
                isRunning = false
                stopAwareSleep(5000)
                continue
            }
            if (model == null) {
                if (SystemClock.elapsedRealtime() - lastModelAttempt > 60000) {
                    lastModelAttempt = SystemClock.elapsedRealtime()
                    try {
                        model = Model(dir.absolutePath)
                        recognizer = null
                        DeviceControlService.log("كلمة التنبيه: حمّل نموذج Vosk من ${dir.name}")
                    } catch (e: Exception) {
                        lastError = "فشل تحميل النموذج: ${e.message}"
                        DeviceControlService.log("كلمة التنبيه: $lastError")
                        isRunning = false
                        stopAwareSleep(10000)
                        continue
                    }
                } else {
                    stopAwareSleep(2000)
                    continue
                }
            }
            if (recognizer == null) {
                try {
                    val grammar = JSONArray().apply {
                        put("[unk]")
                        phrases(this@WakeWordService).forEach { put(it) }
                    }
                    recognizer = Recognizer(model, SAMPLE_RATE.toFloat(), grammar.toString())
                    lastError = ""
                } catch (e: Exception) {
                    lastError = "فشل إنشاء المتعرف: ${e.message}"
                    stopAwareSleep(5000)
                    continue
                }
            }

            // فتح الميكروفون (16kHz أحادي PCM16)
            val bufSize = maxOf(AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 8192)
            var audioRecord: AudioRecord? = null
            try {
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize * 2)
                if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    lastError = "تعذر فتح الميكروفون"
                    SystemClock.sleep(5000)
                    continue
                }
                isRunning = true
                audioRecord.startRecording()
                val buf = ByteArray(4096)
                var prefChecks = 0
                while (!stopFlag) {
                    // البوابات: بطارية منخفضة أو مكالمة → توقف مؤقت (نوم يقبل الإيقاف)
                    val battery = batteryPct(this)
                    if (battery != null && battery < BATTERY_MIN) {
                        stopAwareSleep(30000)
                        continue
                    }
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    if (am.mode == AudioManager.MODE_IN_CALL ||
                        am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                        stopAwareSleep(2000)
                        continue
                    }
                    // كل ~6 ثوان: هل شُغّل الاستماع المستمر من الإعدادات؟
                    // (خطة احتياط إن فشلت إعادة تشغيل الخدمة هناك)
                    prefChecks++
                    if (prefChecks >= 50) {
                        prefChecks = 0
                        if (continuousMode(this)) break
                    }
                    val n = audioRecord.read(buf, 0, buf.size)
                    if (n <= 0) {
                        stopAwareSleep(100)
                        continue
                    }
                    if (recognizer!!.acceptWaveForm(buf, n)) {
                        val text = jsonText(recognizer!!.result)
                        if (text != null && text in phrases(this)) {
                            onWakeHit(audioRecord)
                        }
                    } else {
                        val partial = jsonText(recognizer!!.partialResult)
                        if (partial != null && partial in phrases(this)) {
                            onWakeHit(audioRecord)
                        }
                    }
                }
            } catch (e: Exception) {
                lastError = "خطأ في حلقة الاستماع: ${e.message}"
                stopAwareSleep(3000)
            } finally {
                try { audioRecord?.release() } catch (_: Exception) {}
                isRunning = false
            }
        }
    }

    // ================= الاستماع المستمر (بلا كلمة تنبيه) =================

    /**
     * وضع الاستماع المستمر (بلا «يا إيكو»): كل جملة تُقطّع بنفس حد السكون
     * (RMS أقل من العتبة 1.5 ثانية، أو 8 ثوان حداً أقصى) ثم تُسلَّم صوتاً
     * للوكيل على 8090 — هو يفكها بـ vosk/whisper في Termux. المزايا:
     *  - بلا نموذج Vosk في التطبيق (mode الشاشة الرئيسية بلا استيراد).
     *  - بلا المتعرف الصوتي للنظام — الميكروفون بيد هذه الخدمة وحدها
     *    فلا تعارض مع Termux:API.
     *  - القرار النقي (متى تنتهي الجملة) في WakeAudio.segmentVerdict — مختبر.
     * يخرج فقط عند: التوقف، أو إطفاء الوضع من الإعدادات (تُعاد الخدمة
     * فتدخل مسار كلمة التنبيه من جديد).
     */
    private fun continuousListenLoop() {
        lastError = ""
        val bufSize = maxOf(AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 8192)
        var audioRecord: AudioRecord? = null
        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize * 2)
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                lastError = "تعذر فتح الميكروفون"
                isRunning = false
                stopAwareSleep(5000)
                return
            }
            isRunning = true
            audioRecord.startRecording()
            val buf = ByteArray(3200)                     // 200ms في كل قراءة
            val bytesPerMs = SAMPLE_RATE / 1000 * 2
            val threshold = silenceRms(this)
            DeviceControlService.log("الاستماع المستمر: يعمل — كل جملة (فوق 0.5 ثانية) تصير أمراً")

            while (!stopFlag) {
                // بوابات الاستئناف نفسها: بطارية منخفضة / مكالمة
                val battery = batteryPct(this)
                if (battery != null && battery < BATTERY_MIN) {
                    stopAwareSleep(30000)
                    continue
                }
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (am.mode == AudioManager.MODE_IN_CALL ||
                    am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    stopAwareSleep(2000)
                    continue
                }
                // أطفأ المستخدم الوضع من الإعدادات؟ اخرج للحلقة الخارجية
                if (!continuousMode(this)) break

                // ١) انتظر بداية كلام — نافذة أعلى من حد السكون
                var n = audioRecord.read(buf, 0, buf.size)
                if (n <= 0) {
                    stopAwareSleep(100)
                    continue
                }
                if (WakeAudio.rms16(buf, n) < threshold) continue

                // ٢) سجّل الجملة حتى حد السكون أو الحد الأقصى
                val pcm = ByteArrayOutputStream()
                pcm.write(buf, 0, n)
                var totalMs = n / bytesPerMs.toLong()
                var silenceMs = 0L
                val startedAt = SystemClock.elapsedRealtime()
                while (totalMs < MAX_COMMAND_MS && !stopFlag) {
                    n = audioRecord.read(buf, 0, buf.size)
                    if (n <= 0) break
                    pcm.write(buf, 0, n)
                    totalMs += n / bytesPerMs.toLong()
                    val windowMs = n / bytesPerMs.toLong()
                    if (WakeAudio.rms16(buf, n) < threshold) silenceMs += windowMs else silenceMs = 0
                    when (WakeAudio.segmentVerdict(
                            totalMs, silenceMs, pcm.size(),
                            MAX_COMMAND_MS.toLong(), SILENCE_STOP_MS.toLong())) {
                        WakeAudio.SegmentVerdict.RECORD -> {}
                        WakeAudio.SegmentVerdict.DELIVER -> {
                            // ٣) نغمة تأكيد ثم تسليم الصوت للوكيل (يفكه في Termux)
                            try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60).let {
                                it.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                                SystemClock.sleep(150); it.release() }
                            } catch (_: Exception) {}
                            val wav = WakeAudio.buildWav(pcm.toByteArray())
                            if (deliverCommand(null, wav)) {
                                commandsSent.incrementAndGet()
                                DeviceControlService.log("الاستماع المستمر: سُلّمت جملة للوكيل ✓")
                            }
                            break   // انتهت الجملة — عُد لانتظار الجملة التالية
                        }
                        WakeAudio.SegmentVerdict.DROP -> break   // نبضة ضجيج — تجاهل وانتظر
                    }
                    if (SystemClock.elapsedRealtime() - startedAt > MAX_COMMAND_MS + 300) break
                }
            }
        } catch (e: Exception) {
            lastError = "خطأ في حلقة الاستماع المستمر: ${e.message}"
            stopAwareSleep(3000)
        } finally {
            try { audioRecord?.release() } catch (_: Exception) {}
            isRunning = false
        }
    }

    /**
     * سماع كلمة التنبيه: نغمة، التقاط الأمر، تسليمه للوكيل، استئناف الاستماع.
     *
     * (v4) أولوية الالتقاط — المحلي أولاً (أسلوب PhoneDive، بلا سحابة):
     *  ١) المتعرف العربي المحلي (Vosk ar) على نفس دفق الميكروفون — نص
     *     عربي داخل الجهاز بلا إنترنت ولا متعرف النظام.
     *  ٢) إن غاب النموذج العربي: المتعرف الصوتي للنظام (احتياط قد يطلق سحابة).
     *  ٣) آخر احتياط: تسجيل WAV وسلّمه للوكيل (يفكه بما لديه).
     */
    private fun onWakeHit(audioRecord: AudioRecord) {
        hits.incrementAndGet()
        DeviceControlService.log("كلمة التنبيه: سُمعت! — جارٍ التقاط الأمر…")
        try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60).let {
            it.startTone(ToneGenerator.TONE_PROP_BEEP, 180); SystemClock.sleep(250); it.release() }
        } catch (_: Exception) {}

        try { audioRecord.stop() } catch (_: Exception) {}

        // ١) المتعرف العربي المحلي — نفس الميكروفون، بلا أي إنترنت
        var text: String? = voskCommandCapture(audioRecord)

        // ٢) احتياط: متعرف النظام (٦ ثوان) — فقط إن لم يكن النموذج العربي جاهزاً
        if (text.isNullOrBlank()) {
            text = trySpeechCommand()
        }

        // ٣) آخر احتياط: سجّل الصوت بنفسك وسلّم الملف للوكيل
        var wav: ByteArray? = null
        if (text.isNullOrBlank()) {
            wav = recordCommand(audioRecord)
            if (wav == null) {
                DeviceControlService.log("كلمة التنبيه: لم أسجل أمراً — أعود للاستماع")
            }
        }

        // التسليم للوكيل الدائم في Termux — ببوابات الوحدة 1:
        // بوابة صحة + رمز طازج + إعادة إرسال حتى 30 ثانية + إشعار بسبب محدد
        if (!text.isNullOrBlank() || wav != null) {
            if (deliverCommand(text, wav)) {
                commandsSent.incrementAndGet()
                DeviceControlService.log("كلمة التنبيه: سُلّم الأمر للوكيل ✓")
            }
            // عند الفشل: الإشعار بسبب محدد صادر من داخل deliverCommand (لا رسالة عامة)
        }
        try { audioRecord.startRecording() } catch (_: Exception) {}
    }

    // ================= (v4) الالتقاط العربي المحلي =================

    /** حمّل النموذج العربي في خيط خلفي مرة واحدة عند بدء الخدمة */
    private fun ensureArabicModelAsync() {
        if (arModel != null || arModelLoader?.isAlive == true) return
        val dir = VoskModels.dir(this, VoskModels.Kind.ARABIC) ?: run {
            // غاب النموذج — علّم الخطأ كي لا ينتظر أحدٌ 90 ثانية سدى
            arModelError = "لا يوجد نموذج عربي — نزّله من الإعدادات (نماذج الصوت المحلية)"
            return
        }
        arModelError = ""
        arModelLoader = Thread({
            try {
                val t0 = SystemClock.elapsedRealtime()
                val m = Model(dir.absolutePath)
                arModel = m
                DeviceControlService.log(
                    "الصوت العربي المحلي: جاهز (${SystemClock.elapsedRealtime() - t0}ms من ${dir.name})")
            } catch (e: Exception) {
                arModelError = "فشل تحميل النموذج العربي: ${e.message}"
                DeviceControlService.log("الصوت العربي المحلي: $arModelError")
            }
        }, "eiko-ar-model").also { it.priority = Thread.MIN_PRIORITY; it.start() }
    }

    /**
     * التقاط الأمر بالمتعرف العربي المحلي على نفس الميكروفون المفتوح:
     * يعيد نص الأمر (مجروداً من كلمة التنبيه) أو null إن لم يُسمع أمر.
     * نقطة نهاية Vosk نفسها (acceptWaveForm=true) أو 1.5 ثانية سكون أو 8 ثوان.
     */
    private fun voskCommandCapture(audioRecord: AudioRecord): String? {
        val model = arModel ?: run {
            ensureArabicModelAsync()
            return null   // النموذج ما زال يُحمّل أو غير موجود — احتياط متعرف النظام
        }
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) return null
        var rec: Recognizer? = null
        try {
            rec = Recognizer(model, SAMPLE_RATE.toFloat())
            audioRecord.startRecording()
            val buf = ByteArray(3200)                    // 200ms في كل قراءة
            val bytesPerMs = (SAMPLE_RATE / 1000 * 2).toLong()
            var totalMs = 0L
            var silenceMs = 0L
            val threshold = silenceRms(this)
            val startedAt = SystemClock.elapsedRealtime()
            var got: String? = null
            while (totalMs < MAX_COMMAND_MS && !stopFlag) {
                val n = audioRecord.read(buf, 0, buf.size)
                if (n <= 0) break
                totalMs += n / bytesPerMs
                val windowMs = n / bytesPerMs
                if (WakeAudio.rms16(buf, n) < threshold) silenceMs += windowMs else silenceMs = 0
                if (rec.acceptWaveForm(buf, n)) {        // نقطة نهاية Vosk — انتهت الجملة
                    got = jsonTextRaw(rec.result)
                    break
                }
                if (totalMs > MIN_COMMAND_MS && silenceMs >= SILENCE_STOP_MS) {
                    got = jsonTextRaw(rec.finalResult)    // سكون — اغسل ما سمعته
                    break
                }
                if (SystemClock.elapsedRealtime() - startedAt > MAX_COMMAND_MS + 300) break
            }
            try { audioRecord.stop() } catch (_: Exception) {}
            // جرد كلمة التنبيه إن علقت في نص الأمر («يا إيكو افتح…»)
            val clean = got?.let { ArabicVoice.extractCommand(it) } ?: ""
            return if (clean.isNotEmpty()) clean else null
        } catch (e: Exception) {
            lastError = "خطأ الالتقاط العربي المحلي: ${e.message}"
            try { audioRecord.stop() } catch (_: Exception) {}
            return null
        } finally {
            try { rec?.close() } catch (_: Exception) {}
        }
    }

    /**
     * (v4) حلقة الاستماع الحر بالنموذج العربي — كلمة تنبيه بلا نموذج إنجليزي:
     * نتعرف الجملة حرة، وكل جزئية تُطابق «إيكو» (ArabicVoice) توقظ.
     * الميزة: الكلام العربي الحقيقي يُعرف عربياً (لا تهجئة لاتينية)،
     * والمطابقة نصية مرنة تتسامح مع أخطاء المتعرف.
     * النموذج مشترك مع كل الخدمة (arModel) — لا نسخة ثانية في الذاكرة.
     */
    private fun arabicWakeLoop() {
        ensureArabicModelAsync()
        val deadline = SystemClock.elapsedRealtime() + 90000L
        while (arModel == null && arModelError.isEmpty() && !stopFlag &&
               SystemClock.elapsedRealtime() < deadline) {
            stopAwareSleep(500)
        }
        val model = arModel
        if (model == null) {
            DeviceControlService.log(
                if (arModelError.isNotEmpty()) "كلمة التنبيه العربية: $arModelError — ننام دقيقة ونعيد"
                else "كلمة التنبيه العربية: النموذج لم يجهز في الوقت — ننام دقيقة ونعيد")
            isRunning = false
            stopAwareSleep(60000)
            return
        }
        var recognizer: Recognizer? = null
        while (!stopFlag) {
            if (recognizer == null) {
                try {
                    recognizer = Recognizer(model, SAMPLE_RATE.toFloat())
                    lastError = ""
                } catch (e: Exception) {
                    lastError = "فشل إنشاء المتعرف العربي: ${e.message}"
                    stopAwareSleep(5000)
                    continue
                }
            }
            val bufSize = maxOf(AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 8192)
            var audioRecord: AudioRecord? = null
            var fx: List<AudioEffect> = emptyList()
            try {
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize * 2)
                if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    lastError = "تعذر فتح الميكروفون"
                    SystemClock.sleep(5000)
                    continue
                }
                isRunning = true
                fx = attachVoiceFx(audioRecord)
                audioRecord.startRecording()
                val buf = ByteArray(3200)
                var prefChecks = 0
                var hit = false
                while (!stopFlag) {
                    val battery = batteryPct(this)
                    if (battery != null && battery < BATTERY_MIN) { stopAwareSleep(30000); continue }
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    if (am.mode == AudioManager.MODE_IN_CALL ||
                        am.mode == AudioManager.MODE_IN_COMMUNICATION) { stopAwareSleep(2000); continue }
                    prefChecks++
                    if (prefChecks >= 30) {
                        prefChecks = 0
                        if (continuousMode(this)) break
                    }
                    val n = audioRecord.read(buf, 0, buf.size)
                    if (n <= 0) { stopAwareSleep(100); continue }
                    var text: String? = null
                    if (recognizer!!.acceptWaveForm(buf, n)) {
                        text = jsonTextRaw(recognizer!!.result)
                    } else {
                        text = jsonTextRaw(recognizer!!.partialResult)
                    }
                    if (text != null && ArabicVoice.containsWakeWord(text)) {
                        hit = true
                        break
                    }
                }
                if (hit && !stopFlag) {
                    try { audioRecord.stop() } catch (_: Exception) {}
                    onWakeHit(audioRecord)
                    try { audioRecord.startRecording() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                lastError = "خطأ في حلقة كلمة التنبيه العربية: ${e.message}"
                stopAwareSleep(3000)
            } finally {
                releaseVoiceFx(fx)
                try { audioRecord?.release() } catch (_: Exception) {}
                isRunning = false
            }
            // متعرف جديد فوق نفس النموذج — حالة الجملة القديمة أُفرغت بالأمر
            try { recognizer?.close() } catch (_: Exception) {}
            recognizer = null
        }
        try { recognizer?.close() } catch (_: Exception) {}
    }

    /**
     * (v4) الاستماع المستمر المحلي: النموذج العربي يفك كل جملة داخل الجهاز
     * ويسلّمها نصاً للوكيل — بلا WAV ولا متعرف سحابي (المشكلة الجذرية
     * «سمع الجملة ولم يفكها أحد» تنتهي هنا). قطع الجمل إما بنقطة نهاية
     * Vosk نفسها أو بحد السكون (نفس أرقام حلقة WAV القديمة — متسقة).
     */
    private fun continuousVoskLoop() {
        lastError = ""
        // النموذج العربي: حمّله الآن (يُحمّل عادة من onStartCommand في الخلفية)
        ensureArabicModelAsync()
        val deadline = SystemClock.elapsedRealtime() + 90000L
        while (arModel == null && arModelError.isEmpty() && !stopFlag &&
               SystemClock.elapsedRealtime() < deadline) {
            stopAwareSleep(500)
        }
        val model = arModel
        if (model == null) {
            DeviceControlService.log(
                if (arModelError.isNotEmpty()) "الاستماع المستمر المحلي: $arModelError — نرجع لمسار الصوت"
                else "الاستماع المستمر المحلي: النموذج لم يجهز في الوقت — نرجع لمسار الصوت")
            continuousListenLoop()
            return
        }
        val bufSize = maxOf(AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 8192)
        var audioRecord: AudioRecord? = null
        var recognizer: Recognizer? = null
        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize * 2)
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                lastError = "تعذر فتح الميكروفون"
                isRunning = false
                stopAwareSleep(5000)
                return
            }
            recognizer = Recognizer(model, SAMPLE_RATE.toFloat())
            isRunning = true
            val fx = attachVoiceFx(audioRecord)
            audioRecord.startRecording()
            val buf = ByteArray(3200)                    // 200ms
            val bytesPerMs = (SAMPLE_RATE / 1000 * 2).toLong()
            val threshold = silenceRms(this)
            var silenceMs = 0L
            var utteranceMs = 0L
            var spoke = false
            DeviceControlService.log("الاستماع المستمر المحلي: يعمل — كل جملة تُفك عربياً داخل الجهاز وتُسلّم نصاً")
            while (!stopFlag) {
                val battery = batteryPct(this)
                if (battery != null && battery < BATTERY_MIN) { stopAwareSleep(30000); continue }
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (am.mode == AudioManager.MODE_IN_CALL ||
                    am.mode == AudioManager.MODE_IN_COMMUNICATION) { stopAwareSleep(2000); continue }
                if (!continuousMode(this)) break

                val n = audioRecord.read(buf, 0, buf.size)
                if (n <= 0) { stopAwareSleep(100); continue }

                // تهدئة بعد كل جملة مسلّمة — لا يسمع صدى نطق النتيجة من الوكيل
                if (SystemClock.elapsedRealtime() < micCooldownUntilMs) continue
                utteranceMs += n / bytesPerMs

                if (WakeAudio.rms16(buf, n) < threshold) {
                    // سكون — إن كان قبله كلام: اغسل المتعرف وسلّم الجملة
                    silenceMs += n / bytesPerMs
                    if (spoke && silenceMs >= SILENCE_STOP_MS) {
                        val text = jsonTextRaw(recognizer!!.finalResult)
                        try { recognizer!!.reset() } catch (_: Exception) {}
                        spoke = false
                        silenceMs = 0
                        utteranceMs = 0
                        if (text != null && text.isNotBlank()) deliverLocal(text)
                    }
                    continue
                }
                silenceMs = 0
                // سقف الجملة: خطاب متصل طويل (راديو/تلفاز) — قطّعه عند 10 ثوان
                if (spoke && utteranceMs > MAX_CONTINUOUS_MS) {
                    val text = jsonTextRaw(recognizer!!.finalResult)
                    try { recognizer!!.reset() } catch (_: Exception) {}
                    spoke = false
                    silenceMs = 0
                    utteranceMs = 0
                    if (text != null && text.isNotBlank()) deliverLocal(text)
                    continue
                }
                if (recognizer!!.acceptWaveForm(buf, n)) {
                    // نقطة نهاية Vosk — جملة كاملة
                    val text = jsonTextRaw(recognizer!!.result)
                    try { recognizer!!.reset() } catch (_: Exception) {}
                    spoke = false
                    silenceMs = 0
                    utteranceMs = 0
                    if (text != null && text.isNotBlank()) deliverLocal(text)
                } else {
                    spoke = true
                }
            }
            releaseVoiceFx(fx)
        } catch (e: Exception) {
            lastError = "خطأ في الاستماع المستمر المحلي: ${e.message}"
            stopAwareSleep(3000)
        } finally {
            try { recognizer?.close() } catch (_: Exception) {}
            try { audioRecord?.release() } catch (_: Exception) {}
            isRunning = false
        }
    }

    /** تسليم جملة محلية فُكّت داخل الجهاز: جرد التنبيه، صوت إن كانت كلمة وحدَها */
    private fun deliverLocal(text: String) {
        val clean = ArabicVoice.extractCommand(text)
        if (clean.isEmpty()) {          // «يا ايكو» وحدها في الوضع المستمر — ليست أمراً
            DeviceControlService.log("الاستماع المستمر: كلمة تنبيه وحدها — تجاهل")
            return
        }
        try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60).let {
            it.startTone(ToneGenerator.TONE_PROP_BEEP, 120); SystemClock.sleep(150); it.release() }
        } catch (_: Exception) {}
        // تهدئة بعدها — لا يسمع صدى نتيجة الوكيل فيُعاملها كأمر جديد
        micCooldownUntilMs = SystemClock.elapsedRealtime() + 2000L
        if (deliverCommand(clean, null)) {
            commandsSent.incrementAndGet()
            DeviceControlService.log("الاستماع المستمر المحلي: سُلّم «$clean» للوكيل ✓")
        }
    }

    /** (v4 — أسلوب PhoneDive) إلغاء صدى الميكروفون + كبت الضجيج على دفق
     * الميكروفون المفتوح: يمنع نطق إيكو نفسه (نتيجة الوكيل بصوت Termux)
     * أن يوقظ كلمة التنبيه في الوضع المستمر، ويحسن دقة التعرف في الضجيج.
     * أفضل جهد: إن لم يدعمها الجهاز نتجاهل بصمت — لا نعطل الاستماع أبداً.
     * المؤثرات تُعاد من الدالة لتُحرَّر عند إغلاق الميكروفون (بلا تسريبات).
     */
    private fun attachVoiceFx(rec: AudioRecord): List<AudioEffect> {
        val fx = ArrayList<AudioEffect>(2)
        try {
            AcousticEchoCanceler.create(rec.audioSessionId)?.let { aec ->
                aec.setEnabled(true)
                fx.add(aec)
            }
        } catch (_: Exception) {}
        try {
            NoiseSuppressor.create(rec.audioSessionId)?.let { ns ->
                ns.setEnabled(true)
                fx.add(ns)
            }
        } catch (_: Exception) {}
        return fx
    }

    private fun releaseVoiceFx(fx: List<AudioEffect>) {
        for (e in fx) {
            try { e.setEnabled(false) } catch (_: Exception) {}
            try { e.release() } catch (_: Exception) {}
        }
    }

    /** نص خام من JSON نتيجة Vosk (بلا lowercase — النص العربي يُرسل كما هو) */
    private fun jsonTextRaw(raw: String): String? = try {
        val text = JSONObject(raw).optString("text", "").trim()
        text.ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    /** المتعرف الصوتي للنظام بدون واجهة (يعمل داخل الخدمة) — قد يرجع نصاً عربياً جيداً */
    private fun trySpeechCommand(): String? {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return null
        val done = CountDownLatch(1)
        val out = arrayOfNulls<String>(1)
        mainHandler.post {
            try {
                val sr = SpeechRecognizer.createSpeechRecognizer(this)
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle) {
                        val list = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        out[0] = list?.firstOrNull() ?: ""
                        done.countDown()
                        sr.destroy()
                    }
                    override fun onError(error: Int) { done.countDown(); sr.destroy() }
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar")
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                sr.startListening(intent)
                // شبكة أمان: إن لم يرجع شيء خلال ٦ ثوان نخسره ونستخدم التسجيل
                mainHandler.postDelayed({ done.countDown(); try { sr.destroy() } catch (_: Exception) {} }, 6200)
            } catch (e: Exception) {
                done.countDown()
            }
        }
        done.await(7, TimeUnit.SECONDS)
        return out[0]?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * تسجيل الأمر: حتى 8 ثوان، توقف بعد 1.5 ثانية سكون (RMS تحت العتبة).
     * إصلاح دقة: زمن التسجيل يُحسب من البايتات المقروءة فعلاً (كل قراءة قد
     * تعيد أقل من حجم المخزن) — كان يفترض 200ms لكل قراءة فيقطع الأمر مبكراً.
     */
    private fun recordCommand(audioRecord: AudioRecord): ByteArray? {
        try {
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) return null
            audioRecord.startRecording()
            val pcm = ByteArrayOutputStream()
            val buf = ByteArray(3200)  // 200ms كحد أقصى في كل قراءة
            val bytesPerMs = SAMPLE_RATE / 1000 * 2   // 16kHz × قناة × PCM16
            var totalMs = 0L
            var silenceMs = 0L
            val threshold = silenceRms(this)
            val startedAt = SystemClock.elapsedRealtime()
            while (totalMs < MAX_COMMAND_MS) {
                val n = audioRecord.read(buf, 0, buf.size)
                if (n <= 0) break
                pcm.write(buf, 0, n)
                totalMs += n / bytesPerMs
                if (totalMs > MIN_COMMAND_MS) {
                    val windowMs = n / bytesPerMs
                    if (WakeAudio.rms16(buf, n) < threshold) silenceMs += windowMs else silenceMs = 0
                    if (silenceMs >= SILENCE_STOP_MS) break
                }
                if (SystemClock.elapsedRealtime() - startedAt > MAX_COMMAND_MS + 300) break
            }
            try { audioRecord.stop() } catch (_: Exception) {}
            val bytes = pcm.toByteArray()
            if (bytes.size < SAMPLE_RATE / 2) return null   // أقل من نصف ثانية — بلا أمر
            return WakeAudio.buildWav(bytes)
        } catch (e: Exception) {
            lastError = "فشل تسجيل الأمر: ${e.message}"
            return null
        }
    }

    // ================= التسليم للوكيل (الوحدة 1 — إصلاح جذر «الوكيل غير متصل») =================

    /**
     * زر «إعادة إرسال الأمر» من إشعار الفشل — آخر أمر محفوظ بلا ازدواج تسليم.
     */
    private fun retryLastCommand() {
        val text = lastCommandText
        val wav = lastCommandWav
        if (text.isNullOrBlank() && wav == null) {
            DeviceControlService.log("إعادة الإرسال: لا أمر محفوظ حديثاً — قل «يا إيكو» ثم أمرك")
            return
        }
        if (delivering) {
            DeviceControlService.log("إعادة الإرسال: التسليم جارٍ الآن بالفعل")
            return
        }
        Thread { deliverCommand(text, wav) }.also { it.start() }
    }

    /**
     * التسليم ببوابات الوحدة 1 — القرارات كلها في BridgeClient.Delivery (نقية مختبرة):
     * ١) بوابة الصحة أولاً: GET /health بلا رمز (فورية ثم 500ms → 1s → 2s).
     * ٢) رمز إقران طازج يُقرأ قبل كل POST من SharedPreferences (لا نسخة قديمة).
     * ٣) دورة إرسال كل 3 ثوان حتى 30 ثانية (الوكيل قد يُحيا خلالها من زر التشغيل).
     * ٤) 401 → إعادة قراءة الرمز ومحاولة فورية واحدة ثم رسالة إقران صريحة.
     * ٥) 404 → إيقاف فوري برسالة «حدّث الوكيل» (تطبيق حديث مع وكيل قديم).
     * ٦) فشل كامل → إشعار «أمرك لم يصل» مع زرّي [إعادة إرسال الأمر][تشغيل الوكيل].
     */
    private fun deliverCommand(text: String?, wav: ByteArray?): Boolean {
        lastCommandText = text
        lastCommandWav = wav
        delivering = true
        val machine = BridgeClient.Delivery()
        try {
            val startedAt = SystemClock.elapsedRealtime()
            var firstCycle = true
            while (!stopFlag &&
                   SystemClock.elapsedRealtime() - startedAt < BridgeClient.COMMAND_RETRY_WINDOW_MS &&
                   machine.beginCycle()) {
                // ١) بوابة الصحة: أول دورة بتراجع كامل (500ms → 1s → 2s) والبقية فحص سريع
                val healthy = if (firstCycle) awaitHealthGate() else pingHealthOnce()
                firstCycle = false
                val res = if (healthy) postToTermux(text, wav)
                          else BridgeClient.PostResult(BridgeClient.Outcome.Dead, null)
                // ٢) قرار الآلة النقية بعد كل نتيجة
                when (val action = machine.afterPost(res.outcome)) {
                    is BridgeClient.Delivery.Action.Delivered -> {
                        lastError = ""
                        lastCommandWav = null   // نجح — حرّر الصوت المحفوظ
                        return true
                    }
                    is BridgeClient.Delivery.Action.Abort -> {
                        failDelivery(action.outcome)
                        return false
                    }
                    BridgeClient.Delivery.Action.RetryNowWithFreshToken -> {
                        // 401: أعد قراءة الرمز (ربما جُدِّد للتو) وأرسل فورية واحدة
                        tokenHolder.invalidate()
                        val quick = postToTermux(text, wav)
                        when (val quickAction = machine.afterPost(quick.outcome)) {
                            is BridgeClient.Delivery.Action.Delivered -> {
                                lastError = ""
                                lastCommandWav = null
                                return true
                            }
                            is BridgeClient.Delivery.Action.Abort -> {
                                failDelivery(quickAction.outcome)
                                return false
                            }
                            else -> stopAwareSleep(BridgeClient.COMMAND_RETRY_DELAY_MS)
                        }
                    }
                    BridgeClient.Delivery.Action.WaitAndPost ->
                        stopAwareSleep(BridgeClient.COMMAND_RETRY_DELAY_MS)
                }
            }
            failDelivery(BridgeClient.Outcome.Dead)
            return false
        } finally {
            delivering = false
        }
    }

    /** إشعار فشل التسليم بسبب محدد + أزرار الإصلاح (الوحدة 1) */
    private fun failDelivery(outcome: BridgeClient.Outcome) {
        lastError = BridgeClient.outcomeTitle(outcome)
        DeviceControlService.log(
            "كلمة التنبيه: $lastError — ${BridgeClient.outcomeDetail(outcome)}")
        WakeNotifier.notifyCommandFailed(this, outcome)
    }

    /** فحص صحة واحد: GET /health بلا رمز — 200 = الوكيل حي (لا يرفضها الوكيل v7+) */
    private fun pingHealthOnce(): Boolean = try {
        val conn = URL(BridgeClient.HEALTH_URL).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 1500
        conn.readTimeout = 1500
        try { conn.responseCode == 200 } finally { conn.disconnect() }
    } catch (_: Exception) { false }

    /**
     * بوابة الصحة قبل أول إرسال: محاولة فورية ثم 3 إعادات بتراجع 500ms → 1s → 2s —
     * يغطي سيناريو «سامسونج أوقف الوكيل لحظة نطق كلمة التنبيه ثم يُحيا».
     */
    private fun awaitHealthGate(): Boolean {
        if (pingHealthOnce()) return true
        for (delay in BridgeClient.HEALTH_BACKOFF_MS) {
            stopAwareSleep(delay)
            if (stopFlag) return false
            if (pingHealthOnce()) return true
        }
        return false
    }

    /** إرسال واحد إلى /wake-command — يرجع النتيجة مصنفة (لا استثناء مبتلع بلا سبب) */
    private fun postToTermux(text: String?, wav: ByteArray?): BridgeClient.PostResult {
        var conn: HttpURLConnection? = null
        return try {
            val body = JSONObject()
            if (!text.isNullOrBlank()) body.put("text", text)
            if (wav != null) body.put("audio_base64_wav", Base64.encodeToString(wav, Base64.NO_WRAP))
            body.put("source", "wake")
            conn = URL(BridgeClient.COMMAND_URL).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 2500
            conn.readTimeout = 6000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty(AuthToken.HEADER, tokenHolder.current())
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val respBody = if (code == 200)
                conn.inputStream.bufferedReader().use { it.readText() } else null
            BridgeClient.PostResult(BridgeClient.classify(code), respBody)
        } catch (_: Exception) {
            // لا اتصال أصلاً (الوكيل متوقف) — صنف Dead يفعّل إعادة المحاولة المجدولة
            BridgeClient.PostResult(BridgeClient.Outcome.Dead, null)
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * مستمع تفضيلات (الوحدة 1): أي تغيير في ملف رمز الإقران يُبطل المخزون —
     * فالطلب التالي يقرأ الرمز الجديد حتى لو تغيّر لحظة إرسال الطلب السابق.
     */
    private fun registerTokenListener() {
        if (prefsListener != null) return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            tokenHolder.invalidate()
            DeviceControlService.log("جُدِّد رمز الإقران — سيُستخدم الرمز الجديد في الطلب التالي")
        }
        getSharedPreferences(AuthToken.PREFS_NAME, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(listener)
        prefsListener = listener
    }

    // ================= المعايرة (POST /wake {"action":"calibrate"}) =================

    /**
     * --wake-calibrate: نقيس أرضية الضجيج المحيط (٣ ثوان صمت) ونضبط حد السكون
     * أربع أضعافها (مع حد أدنى) — فلا ينقطع تسجيل الأمر في غرفة هادئة، ولا
     * يمتد في الشارع. يرجع القياسات لعرضها.
     */
    fun calibrate(): JSONObject {
        val bufSize = maxOf(AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 8192)
        var audio: AudioRecord? = null
        return try {
            audio = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize * 2)
            if (audio.state != AudioRecord.STATE_INITIALIZED) {
                JSONObject().put("ok", false).put("error", "تعذر فتح الميكروفون للمعايرة")
            } else {
                audio.startRecording()
                val buf = ByteArray(3200)
                var noiseSum = 0.0
                var windows = 0
                val deadline = SystemClock.elapsedRealtime() + 3000
                while (SystemClock.elapsedRealtime() < deadline) {
                    val n = audio.read(buf, 0, buf.size)
                    if (n > 0) { noiseSum += WakeAudio.rms16(buf, n); windows++ }
                }
                audio.stop()
                val noise = if (windows > 0) noiseSum / windows else 0.0
                val newThreshold = maxOf(noise * 4, 250.0)
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putFloat(KEY_SILENCE_RMS, newThreshold.toFloat()).apply()
                JSONObject().put("ok", true)
                    .put("noise_rms", (noise * 100).toInt() / 100.0)
                    .put("new_silence_rms", (newThreshold * 100).toInt() / 100.0)
                    .put("windows", windows)
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "فشلت المعايرة: ${e.message}")
        } finally {
            try { audio?.release() } catch (_: Exception) {}
        }
    }

    private fun jsonText(raw: String): String? = try {
        val text = JSONObject(raw).optString("text", "").trim().lowercase()
        text.ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    // ================= الخدمة الأمامية والإشعار =================

    private fun startForegroundWithNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "كلمة التنبيه", NotificationManager.IMPORTANCE_LOW))
        }
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            if (android.os.Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            if (android.os.Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val builder = if (android.os.Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(this)
        // وضع الاستماع المستمر: نص الإشعار يعكس الوضع (بلا كلمة تنبيه)
        val continuous = continuousMode(this)
        val notification = builder
            .setContentTitle(if (continuous) "إيكو يستمع باستمرار" else "إيكو يستمع لـ «يا إيكو»")
            .setContentText(if (continuous)
                "تكلم بأمرك مباشرة — كل جملة تُسلَّم للوكيل"
                else "قل: يا إيكو ثم أمرك — البطارية أقل من 15% يوقفه مؤقتاً")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .addAction(0, "إيقاف", stopPi)
            .build()
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}

/** فحص صلاحية الميكروفون (منطق مستقل لاختباره) */
object WakeAudioPermission {
    fun granted(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
}
