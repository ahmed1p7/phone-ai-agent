package com.eiko.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Eiko-Dive 1.1 — محرك الصوت السلس:
 *  1) TTS عربي محلي (Locale("ar")) عبر محرك النظام.
 *  2) Barge-in: VAD أثناء النطق → tts.stop() فوراً ومسح الطابور.
 *  3) AudioFocus مؤقت أثناء الكلام ثم تركه.
 *  4) إيقاف الاستماع عند القفل/المكالمة/30 دقيقة خمول.
 * لا يخرج أي صوت من الجهاز.
 */
object VoiceEngine {
    const val IDLE_SLEEP_MS = 30 * 60 * 1000L
    private const val UTTERANCE_ID = "eiko-tts"

    private var appContext: Context? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var initialised = false

    @Volatile var isSpeaking = false; private set
    val bargeInCount = AtomicInteger()
    @Volatile var lastActivityAt = SystemClock.elapsedRealtime(); private set
    @Volatile var listeningPaused = false; private set
    @Volatile var pauseReason = ""; private set
    @Volatile var vad: VadTracker? = null; private set

    // مفاتيح الإعدادات (كلها محلية)
    @Volatile var bargeInEnabled = true
    @Volatile var arabicTtsEnabled = true
    @Volatile var riskConfirmEnabled = true
    @Volatile var blockPasswords = true
    @Volatile var touchInterrupt = true

    private val mainHandler = Handler(Looper.getMainLooper())
    private var focusRequest: AudioFocusRequest? = null

    fun init(context: Context) {
        if (initialised) return
        synchronized(this) {
            if (initialised) return
            initialised = true
            appContext = context.applicationContext
            vad = VadTracker(VadDetector.fromAssets(appContext!!))
            initTts(appContext!!)
            registerScreenReceiver(appContext!!)
            startIdleWatchdog()
        }
    }

    private fun initTts(context: Context) {
        try {
            tts = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    try {
                        val r = tts?.setLanguage(Locale("ar"))
                        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                            DeviceControlService.log("الصوت: محرك TTS العربي غير مثبت في النظام")
                        }
                        tts?.setSpeechRate(1.0f)
                        tts?.setOnUtteranceProgressListener(progressListener)
                        ttsReady = true
                        DeviceControlService.log("الصوت: محرك النطق المحلي جاهز (ar)")
                    } catch (e: Exception) {
                        DeviceControlService.log("الصوت: تعذر ضبط النطق — ${e.message}")
                    }
                } else DeviceControlService.log("الصوت: فشل تهيئة محرك النطق ($status)")
            }
        } catch (e: Exception) {
            DeviceControlService.log("الصوت: تعذر إنشاء محرك النطق — ${e.message}")
        }
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) { isSpeaking = true }
        override fun onDone(utteranceId: String?) { isSpeaking = false; abandonFocus() }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) { isSpeaking = false; abandonFocus() }
    }

    fun speak(text: String?) {
        val line = text?.trim().orEmpty()
        if (line.isEmpty()) return
        if (!arabicTtsEnabled) { DeviceControlService.log("الصوت: النطق معطّل — $line"); return }
        val engine = tts
        if (!ttsReady || engine == null) { DeviceControlService.log("الصوت: المحرك غير جاهز — $line"); return }
        noteActivity(); requestFocus()
        try {
            engine.speak(line, TextToSpeech.QUEUE_FLUSH, android.os.Bundle(), UTTERANCE_ID)
            isSpeaking = true
        } catch (e: Exception) { DeviceControlService.log("الصوت: فشل النطق — ${e.message}") }
    }

    fun stopSpeaking() {
        try { tts?.stop() } catch (_: Exception) {}
        isSpeaking = false
        abandonFocus()
    }

    /** يُغذّى من مالك الميكروفون: VAD + قرار barge-in. @return true إن أُسكت النطق */
    fun feedAudio(chunk: ShortArray, length: Int): Boolean {
        val tracker = vad ?: return false
        val event = try { tracker.feed(chunk, 0, length) } catch (_: Exception) { return false }
        if (event == VadTracker.Event.SPEECH_START) {
            noteActivity()
            if (!bargeInEnabled) return false
            if (isSpeaking) {
                bargeInCount.incrementAndGet()
                stopSpeaking()
                DeviceControlService.log("الصوت: مقاطعة المستخدم (barge-in) — أُسكت النطق")
                return true
            }
        }
        return false
    }

    fun noteActivity() { lastActivityAt = SystemClock.elapsedRealtime() }

    fun pauseListening(reason: String) {
        listeningPaused = true; pauseReason = reason
        DeviceControlService.log("الصوت: إيقاف الاستماع — $reason")
    }

    fun resumeListening() {
        if (!listeningPaused) return
        listeningPaused = false; pauseReason = ""; noteActivity()
        DeviceControlService.log("الصوت: استئناف الاستماع")
    }

    fun canListen(context: Context): Boolean {
        if (listeningPaused) return false
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        return when (am.mode) {
            AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_RINGTONE -> false
            else -> true
        }
    }

    private fun requestFocus() {
        val ctx = appContext ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        } catch (_: Exception) {}
    }

    private fun abandonFocus() {
        val ctx = appContext ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
    }

    private fun registerScreenReceiver(context: Context) {
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_OFF -> pauseListening("الشاشة مقفلة")
                        Intent.ACTION_SCREEN_ON -> if (pauseReason == "الشاشة مقفلة") resumeListening()
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, filter)
        } catch (e: Exception) { DeviceControlService.log("الصوت: تعذر تسجيل مستقبل الشاشة — ${e.message}") }
    }

    private fun startIdleWatchdog() {
        val r = object : Runnable {
            override fun run() {
                try {
                    if (!listeningPaused &&
                        SystemClock.elapsedRealtime() - lastActivityAt >= IDLE_SLEEP_MS) {
                        pauseListening("خمول 30 دقيقة")
                    }
                } catch (_: Exception) {}
                mainHandler.postDelayed(this, 60_000L)
            }
        }
        mainHandler.postDelayed(r, 60_000L)
    }

    fun statusJson(): org.json.JSONObject {
        val v = vad
        return org.json.JSONObject()
            .put("tts_ready", ttsReady).put("speaking", isSpeaking)
            .put("paused", listeningPaused).put("pause_reason", pauseReason)
            .put("barge_in_count", bargeInCount.get())
            .put("vad", v?.detectorName ?: "none")
            .put("vad_probability", v?.lastProbability ?: 0f)
            .put("speech_ms", v?.speechMs ?: 0L)
    }
}
