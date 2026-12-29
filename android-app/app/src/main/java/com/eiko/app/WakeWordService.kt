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

class WakeWordService : Service() {

    companion object {
        const val CHANNEL_ID = "eiko_wake"
        const val NOTIFICATION_ID = 3
        const val ACTION_STOP = "com.eiko.app.action.WAKE_STOP"
        const val ACTION_RETRY_COMMAND = "com.eiko.app.action.WAKE_RETRY_COMMAND"
        const val ACTION_PTT_START = "com.eiko.app.action.PTT_START"
        const val ACTION_PTT_STOP = "com.eiko.app.action.PTT_STOP"
        const val TERMUX_COMMAND_URL = BridgeClient.COMMAND_URL

        private const val PREFS = "eiko_prefs"
        private const val KEY_ENABLED = "wake_enabled"
        private const val KEY_PHRASES = "wake_phrases"
        private const val KEY_SILENCE_RMS = "wake_silence_rms"

        private const val KEY_CONTINUOUS = "wake_continuous"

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

        fun modelDir(context: Context): File? {
            for (base in listOf(context.getExternalFilesDir(null), context.filesDir)) {
                if (base == null) continue
                val d = File(base, "wake-model")
                if (d.isDirectory && File(d, "conf").exists()) return d
            }
            return null
        }

        fun arabicDir(context: Context): File? =
            VoskModels.dir(context, VoskModels.Kind.ARABIC)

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

        fun setSilenceRms(context: Context, value: Double) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putFloat(KEY_SILENCE_RMS, value.toFloat()).apply()
        }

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

    @Volatile private var lastCommandText: String? = null
    @Volatile private var lastCommandWav: ByteArray? = null
    @Volatile private var delivering = false

    internal val tokenHolder = BridgeClient.TokenHolder { AuthToken.get(this) }
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private var wakeThread: Thread? = null
    @Volatile private var stopFlag = false

    /** جلسة PTT: التقاط أمر واحد ثم إيقاف الاستماع */
    @Volatile private var pttOneShot = false
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var micCooldownUntilMs = 0L

    @Volatile private var arModel: Model? = null
    @Volatile private var arModelError: String = ""
    private var arModelLoader: Thread? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        current = this
        if (ACTION_STOP != intent?.action && !WakeAudioPermission.granted(this)) {
            lastError = "صلاحية الميكروفون غير ممنوحة"
            DeviceControlService.log("كلمة التنبيه: صلاحية الميكروفون غير ممنوحة — افتح التطبيق واضغط زر التفعيل")
            try { stopSelf() } catch (_: Exception) {}
            return START_NOT_STICKY
        }
        try {
            startForegroundWithNotification()
        } catch (e: SecurityException) {
            lastError = "رفض النظام خدمة الميكروفون: ${e.message}"
            DeviceControlService.log("كلمة التنبيه: رفض النظام بدء الخدمة — ${e.message}")
            try { stopSelf() } catch (_: Exception) {}
            return START_NOT_STICKY
        }
        if (ACTION_STOP == intent?.action) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (ACTION_PTT_START == intent?.action) {
            pttOneShot = true
            if (!continuousMode(this)) setContinuousMode(this, true)
            if (wakeThread == null || wakeThread?.isAlive != true) {
                stopFlag = false
                wakeThread = Thread { wakeLoop() }.also { it.start() }
            }
            return START_STICKY
        }
        if (ACTION_PTT_STOP == intent?.action) { pttOneShot = false; return START_STICKY }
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
        ensureArabicModelAsync()
        return START_STICKY
    }

    /** تغذية VAD وbarge-in على مخزن مستقل عن Vosk */
    private fun feedBargeIn(buf: ByteArray, n: Int) {
        if (!VoiceEngine.isSpeaking) return
        val samples = n / 2
        if (samples <= 0) return
        val pcm = ShortArray(samples)
        var i = 0; var j = 0
        while (i + 1 < n && j < samples) {
            pcm[j] = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort()
            i += 2; j++
        }
        VoiceEngine.feedAudio(pcm, samples)
    }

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
        try { arModel?.close() } catch (_: Exception) {}
        arModel = null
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

    private fun wakeLoop() {
        var model: Model? = null
        var recognizer: Recognizer? = null
        var lastModelAttempt = 0L

        while (!stopFlag) {
            if (continuousMode(this)) {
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
                    feedBargeIn(buf, n)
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
            val buf = ByteArray(3200)
            val bytesPerMs = SAMPLE_RATE / 1000 * 2
            val threshold = silenceRms(this)
            DeviceControlService.log("الاستماع المستمر: يعمل — كل جملة (فوق 0.5 ثانية) تصير أمراً")

            while (!stopFlag) {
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
                if (!continuousMode(this)) break

                var n = audioRecord.read(buf, 0, buf.size)
                if (n <= 0) {
                    stopAwareSleep(100)
                    continue
                }
                feedBargeIn(buf, n)
                if (WakeAudio.rms16(buf, n) < threshold) continue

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
                            try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60).let {
                                it.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                                SystemClock.sleep(150); it.release() }
                            } catch (_: Exception) {}
                            val wav = WakeAudio.buildWav(pcm.toByteArray())
                            if (deliverCommand(null, wav)) {
                                commandsSent.incrementAndGet()
                                DeviceControlService.log("الاستماع المستمر: سُلّمت جملة للوكيل ✓")
                            }
                            if (pttOneShot) {
                                pttOneShot = false
                                mainHandler.post { try { stopSelf() } catch (_: Exception) {} }
                            }
                            break
                        }
                        WakeAudio.SegmentVerdict.DROP -> break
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

    private fun onWakeHit(audioRecord: AudioRecord) {
        hits.incrementAndGet()
        DeviceControlService.log("كلمة التنبيه: سُمعت! — جارٍ التقاط الأمر…")
        try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60).let {
            it.startTone(ToneGenerator.TONE_PROP_BEEP, 180); SystemClock.sleep(250); it.release() }
        } catch (_: Exception) {}

        try { audioRecord.stop() } catch (_: Exception) {}

        var text: String? = voskCommandCapture(audioRecord)

        if (text.isNullOrBlank()) {
            text = trySpeechCommand()
        }

        var wav: ByteArray? = null
        if (text.isNullOrBlank()) {
            wav = recordCommand(audioRecord)
            if (wav == null) {
                DeviceControlService.log("كلمة التنبيه: لم أسجل أمراً — أعود للاستماع")
            }
        }

        if (!text.isNullOrBlank() || wav != null) {
            if (deliverCommand(text, wav)) {
                commandsSent.incrementAndGet()
                DeviceControlService.log("كلمة التنبيه: سُلّم الأمر للوكيل ✓")
            }
        }
        try { audioRecord.startRecording() } catch (_: Exception) {}
    }

    private fun ensureArabicModelAsync() {
        if (arModel != null || arModelLoader?.isAlive == true) return
        val dir = VoskModels.dir(this, VoskModels.Kind.ARABIC) ?: run {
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

    private fun voskCommandCapture(audioRecord: AudioRecord): String? {
        val model = arModel ?: run {
            ensureArabicModelAsync()
            return null
        }
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) return null
        var rec: Recognizer? = null
        try {
            rec = Recognizer(model, SAMPLE_RATE.toFloat())
            audioRecord.startRecording()
            val buf = ByteArray(3200)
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
                if (rec.acceptWaveForm(buf, n)) {
                    got = jsonTextRaw(rec.result)
                    break
                }
                if (totalMs > MIN_COMMAND_MS && silenceMs >= SILENCE_STOP_MS) {
                    got = jsonTextRaw(rec.finalResult)
                    break
                }
                if (SystemClock.elapsedRealtime() - startedAt > MAX_COMMAND_MS + 300) break
            }
            try { audioRecord.stop() } catch (_: Exception) {}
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
            try { recognizer?.close() } catch (_: Exception) {}
            recognizer = null
        }
        try { recognizer?.close() } catch (_: Exception) {}
    }

    private fun continuousVoskLoop() {
        lastError = ""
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
            val buf = ByteArray(3200)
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

                if (SystemClock.elapsedRealtime() < micCooldownUntilMs) continue
                utteranceMs += n / bytesPerMs

                if (WakeAudio.rms16(buf, n) < threshold) {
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

    private fun deliverLocal(text: String) {
        val clean = ArabicVoice.extractCommand(text)
        if (clean.isEmpty()) {
            DeviceControlService.log("الاستماع المستمر: كلمة تنبيه وحدها — تجاهل")
            return
        }
        try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60).let {
            it.startTone(ToneGenerator.TONE_PROP_BEEP, 120); SystemClock.sleep(150); it.release() }
        } catch (_: Exception) {}
        micCooldownUntilMs = SystemClock.elapsedRealtime() + 2000L
        if (deliverCommand(clean, null)) {
            commandsSent.incrementAndGet()
            DeviceControlService.log("الاستماع المستمر المحلي: سُلّم «$clean» للوكيل ✓")
        }
    }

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

    private fun jsonTextRaw(raw: String): String? = try {
        val text = JSONObject(raw).optString("text", "").trim()
        text.ifEmpty { null }
    } catch (_: Exception) {
        null
    }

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
                mainHandler.postDelayed({ done.countDown(); try { sr.destroy() } catch (_: Exception) {} }, 6200)
            } catch (e: Exception) {
                done.countDown()
            }
        }
        done.await(7, TimeUnit.SECONDS)
        return out[0]?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun recordCommand(audioRecord: AudioRecord): ByteArray? {
        try {
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) return null
            audioRecord.startRecording()
            val pcm = ByteArrayOutputStream()
            val buf = ByteArray(3200)
            val bytesPerMs = SAMPLE_RATE / 1000 * 2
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
            if (bytes.size < SAMPLE_RATE / 2) return null
            return WakeAudio.buildWav(bytes)
        } catch (e: Exception) {
            lastError = "فشل تسجيل الأمر: ${e.message}"
            return null
        }
    }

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
                val healthy = if (firstCycle) awaitHealthGate() else pingHealthOnce()
                firstCycle = false
                val res = if (healthy) postToTermux(text, wav)
                          else BridgeClient.PostResult(BridgeClient.Outcome.Dead, null)
                when (val action = machine.afterPost(res.outcome)) {
                    is BridgeClient.Delivery.Action.Delivered -> {
                        lastError = ""
                        lastCommandWav = null
                        return true
                    }
                    is BridgeClient.Delivery.Action.Abort -> {
                        failDelivery(action.outcome)
                        return false
                    }
                    BridgeClient.Delivery.Action.RetryNowWithFreshToken -> {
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

    private fun failDelivery(outcome: BridgeClient.Outcome) {
        lastError = BridgeClient.outcomeTitle(outcome)
        DeviceControlService.log(
            "كلمة التنبيه: $lastError — ${BridgeClient.outcomeDetail(outcome)}")
        WakeNotifier.notifyCommandFailed(this, outcome)
    }

    private fun pingHealthOnce(): Boolean = try {
        val conn = URL(BridgeClient.HEALTH_URL).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 1500
        conn.readTimeout = 1500
        try { conn.responseCode == 200 } finally { conn.disconnect() }
    } catch (_: Exception) { false }

    private fun awaitHealthGate(): Boolean {
        if (pingHealthOnce()) return true
        for (delay in BridgeClient.HEALTH_BACKOFF_MS) {
            stopAwareSleep(delay)
            if (stopFlag) return false
            if (pingHealthOnce()) return true
        }
        return false
    }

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
            BridgeClient.PostResult(BridgeClient.Outcome.Dead, null)
        } finally {
            conn?.disconnect()
        }
    }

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

object WakeAudioPermission {
    fun granted(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
}
