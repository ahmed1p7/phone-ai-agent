package com.eiko.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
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
        const val TERMUX_COMMAND_URL = "http://127.0.0.1:8090/wake-command"

        private const val PREFS = "eiko_prefs"
        private const val KEY_ENABLED = "wake_enabled"
        private const val KEY_PHRASES = "wake_phrases"
        private const val KEY_SILENCE_RMS = "wake_silence_rms"

        // الجزء 2 — مفتاحا التخزين علنان لشاشة الإعدادات (نفس المكان الذي تقرأه الخدمة)
        const val PREFS_NAME = PREFS
        const val KEY_SILENCE_NAME = KEY_SILENCE_RMS

        private const val DEFAULT_PHRASES = "eiko,echo,eko,yeko"
        private const val DEFAULT_SILENCE_RMS = 700.0
        private const val BATTERY_MIN = 15

        const val MAX_COMMAND_MS = 8000
        const val SILENCE_STOP_MS = 1500
        const val MIN_COMMAND_MS = 400
        const val SAMPLE_RATE = 16000

        @Volatile var current: WakeWordService? = null

        val active: Boolean get() = current != null && current!!.isRunning

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)

        fun setEnabled(context: Context, value: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, value).apply()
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
                .put("model_ok", modelDir(context) != null)
                .put("model_path", modelDir(context)?.absolutePath ?: "")
                .put("phrases", JSONArray(phrases(context)))
                .put("enabled_pref", isEnabled(context))
                .put("hits", srv?.hits?.get() ?: 0)
                .put("commands_sent", srv?.commandsSent?.get() ?: 0)
                .put("battery_pct", battery)
                .put("battery_low", battery != null && battery < BATTERY_MIN)
                .put("paused_reason",
                    when {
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

    private var wakeThread: Thread? = null
    @Volatile private var stopFlag = false
    private val mainHandler = Handler(Looper.getMainLooper())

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
        if (wakeThread == null || wakeThread?.isAlive != true) {
            stopFlag = false
            wakeThread = Thread { wakeLoop() }.also { it.start() }
        }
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
        DeviceControlService.log("أُوقفت خدمة كلمة التنبيه")
        super.onDestroy()
    }

    // ================= حلقة الاستماع لكلمة التنبيه =================

    private fun wakeLoop() {
        var model: Model? = null
        var recognizer: Recognizer? = null
        var lastModelAttempt = 0L

        while (!stopFlag) {
            val dir = modelDir(this)
            if (dir == null) {
                lastError = "نموذج كلمة التنبيه غير موجود (wake-model)"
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

    /** سماع كلمة التنبيه: نغمة، التقاط الأمر، تسليمه للوكيل، استئناف الاستماع */
    private fun onWakeHit(audioRecord: AudioRecord) {
        hits.incrementAndGet()
        DeviceControlService.log("كلمة التنبيه: سُمعت! — جارٍ التقاط الأمر…")
        try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60).let {
            it.startTone(ToneGenerator.TONE_PROP_BEEP, 180); SystemClock.sleep(250); it.release() }
        } catch (_: Exception) {}

        try { audioRecord.stop() } catch (_: Exception) {}

        // ١) جرب المتعرف الصوتي للنظام (نص عربي أفضل) — ٦ ثوان
        var text: String? = trySpeechCommand()

        // ٢) إن لم يعطِ نصاً: سجّل الصوت بنفسك وسلّم الملف للوكيل (يفكه بـ vosk/whisper)
        var wav: ByteArray? = null
        if (text.isNullOrBlank()) {
            wav = recordCommand(audioRecord)
            if (wav == null) {
                DeviceControlService.log("كلمة التنبيه: لم أسجل أمراً — أعود للاستماع")
            }
        }

        // ٣) التسليم للوكيل الدائم في Termux
        if (!text.isNullOrBlank() || wav != null) {
            val res = postToTermux(text, wav)
            if (res != null && res.optBoolean("ok", false)) {
                commandsSent.incrementAndGet()
                DeviceControlService.log("كلمة التنبيه: سُلّم الأمر للوكيل ✓")
            } else {
                DeviceControlService.log(
                    "كلمة التنبيه: الوكيل لم يقبل الأمر — تأكد: python eiko.py --daemon-start في Termux")
                WakeNotifier.notifyAgentDown(this)
            }
        }
        try { audioRecord.startRecording() } catch (_: Exception) {}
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

    // ================= التسليم للوكيل =================

    private fun postToTermux(text: String?, wav: ByteArray?): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            val body = JSONObject()
            if (!text.isNullOrBlank()) body.put("text", text)
            if (wav != null) body.put("audio_base64_wav", Base64.encodeToString(wav, Base64.NO_WRAP))
            body.put("source", "wake")
            conn = URL(TERMUX_COMMAND_URL).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = 8000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty(AuthToken.HEADER, AuthToken.get(this))
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code == 401) {
                JSONObject().put("ok", false).put("error", "الوكيل رفض رمز الإقران (401)")
            } else if (code == 200) {
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            } else {
                JSONObject().put("ok", false).put("error", "HTTP $code من الوكيل")
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "لا يوجد وكيل: ${e.message}")
        } finally {
            conn?.disconnect()
        }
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
        val notification = builder
            .setContentTitle("إيكو يستمع لـ «يا إيكو»")
            .setContentText("قل: يا إيكو ثم أمرك — البطارية أقل من 15% يوقفه مؤقتاً")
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
