package com.eiko.app

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Eiko-Dive 1.5 — منظّم المهام: حتى 3 مهام متوازية في خانات منفصلة مع
 * ActionMutex حول كل إجراء على الشاشة (لا تتداخل النقرات)، وأعلام تحكم
 * يقرأها الوكيل كل خطوة عبر /dive/state. كل الحالة في الذاكرة داخل التطبيق.
 */
object DiveRuntime {
    const val MAX_PARALLEL_TASKS = 3

    class ActionMutex {
        private val lock = ReentrantLock(true)
        fun <T> run(timeoutMs: Long = 4000L, block: () -> T): T? {
            var acquired = false
            try {
                acquired = lock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)
                if (!acquired) return null
                return block()
            } catch (_: InterruptedException) { return null }
            finally { if (acquired) try { lock.unlock() } catch (_: Exception) {} }
        }
        val busy: Boolean get() = lock.isLocked
    }

    class TaskSlot(val id: Int) {
        var command = ""
        var status = "idle"
        var stepIndex = 0
        var stepTotal = 0
        var stepText = ""
        var startedAt = 0L
        var finishedAt = 0L
        var detail = ""
        fun toJson() = JSONObject()
            .put("id", id).put("command", command).put("status", status)
            .put("step", stepIndex).put("step_total", stepTotal).put("step_text", stepText)
            .put("started_at", startedAt).put("finished_at", finishedAt).put("detail", detail)
    }

    val actionMutex = ActionMutex()
    private val slots = Array(MAX_PARALLEL_TASKS) { TaskSlot(it) }
    private val lock = Any()

    @Volatile var stopRequested = false
    @Volatile var pauseRequested = false
    @Volatile var handsFree = false
    @Volatile var pttActive = false
    @Volatile var pendingCommand: String? = null

    fun startTask(command: String): Int {
        val cmd = command.trim()
        if (cmd.isEmpty()) return -1
        synchronized(lock) {
            stopRequested = false; pauseRequested = false
            val slot = slots.firstOrNull { it.status != "running" && it.status != "paused" } ?: return -1
            slot.command = cmd; slot.status = "running"
            slot.stepIndex = 0; slot.stepTotal = 0; slot.stepText = ""
            slot.startedAt = SystemClock.elapsedRealtime(); slot.finishedAt = 0L; slot.detail = ""
            return slot.id
        }
    }

    fun updateStep(step: Int, total: Int, text: String, slotId: Int = 0) {
        synchronized(lock) {
            val slot = slots.getOrNull(slotId) ?: return
            slot.stepIndex = step; slot.stepTotal = total; slot.stepText = text; slot.status = "running"
        }
        OverlayManager.updateStep(step, total, text, FloatingBarView.Status.WORKING)
    }

    fun finishTask(ok: Boolean, detail: String = "", slotId: Int = 0) {
        synchronized(lock) {
            val slot = slots.getOrNull(slotId) ?: return
            slot.status = if (ok) "done" else "error"
            slot.finishedAt = SystemClock.elapsedRealtime(); slot.detail = detail
        }
        OverlayManager.updateStep(0, 0, detail,
            if (ok) FloatingBarView.Status.DONE else FloatingBarView.Status.ERROR)
    }

    fun activeTaskCount(): Int = synchronized(lock) {
        slots.count { it.status == "running" || it.status == "paused" }
    }

    fun snapshotJson(): JSONObject = synchronized(lock) {
        JSONObject()
            .put("stop_requested", stopRequested).put("pause_requested", pauseRequested)
            .put("hands_free", handsFree).put("ptt_active", pttActive)
            .put("pending_command", pendingCommand ?: JSONObject.NULL)
            .put("mutex_busy", actionMutex.busy)
            .put("active_tasks", activeTaskCount())
            .put("slots", JSONArray().apply { slots.forEach { put(it.toJson()) } })
    }

    fun stopTask(): String {
        stopRequested = true; pauseRequested = false
        VoiceEngine.stopSpeaking()
        finishTask(false, "أُوقفت المهمة بطلبك")
        return "أُوقفت المهمة"
    }

    fun pauseTask(): String { pauseRequested = true; return "توقفت مؤقتاً. قل «تابع» للمتابعة" }
    fun resumeTask(): String { pauseRequested = false; return "تابعت" }

    fun currentActivity(): String {
        synchronized(lock) {
            val running = slots.firstOrNull { it.status == "running" }
                ?: slots.firstOrNull { it.status == "paused" }
                ?: return "لا أعمل على شيء الآن"
            val step = if (running.stepTotal > 0) "الخطوة ${running.stepIndex} من ${running.stepTotal}"
            else "الخطوة ${running.stepIndex}"
            val text = if (running.stepText.isBlank()) "" else ": ${running.stepText}"
            val prefix = if (running.status == "paused") "متوقف مؤقتاً في " else "أعمل الآن على "
            return "$prefix$step$text — ${running.command}"
        }
    }

    fun takePendingCommand(): String? { val c = pendingCommand; pendingCommand = null; return c }
    fun queueCommand(command: String?) { if (!command.isNullOrBlank()) pendingCommand = command.trim() }

    fun toggleHandsFree(context: Context): Boolean {
        handsFree = !handsFree
        OverlayManager.setHandsFreeRing(handsFree)
        if (handsFree) {
            VoiceEngine.noteActivity(); VoiceEngine.resumeListening()
            WakeWordService.requestStart(context)
            VoiceEngine.speak("الوضع الحر مفعّل. أنا أسمعك")
        } else {
            WakeWordService.requestStop(context)
            VoiceEngine.speak("أُوقف الوضع الحر")
        }
        return handsFree
    }

    fun pttStart(context: Context) {
        if (pttActive) return
        pttActive = true
        VoiceEngine.noteActivity(); VoiceEngine.resumeListening()
        try {
            context.startService(Intent(context, WakeWordService::class.java)
                .setAction(WakeWordService.ACTION_PTT_START))
        } catch (_: Exception) {}
        Haptics.taskStart(context)
    }

    fun pttStop(context: Context) {
        if (!pttActive) return
        pttActive = false
        try {
            context.startService(Intent(context, WakeWordService::class.java)
                .setAction(WakeWordService.ACTION_PTT_STOP))
        } catch (_: Exception) {}
        Haptics.tap(context)
    }

    fun fastPathReply(context: Context, utterance: String): String? {
        val router = FastPathRouter(object : FastPathRouter.Actions {
            override fun stopTask() = this@DiveRuntime.stopTask()
            override fun pauseTask() = this@DiveRuntime.pauseTask()
            override fun resumeTask() = this@DiveRuntime.resumeTask()
            override fun silence(): String { VoiceEngine.stopSpeaking(); return "" }
            override fun currentActivity() = this@DiveRuntime.currentActivity()
            override fun closeForegroundApp(): String {
                val ok = DeviceControlService.instance?.closeForegroundApp() ?: false
                return if (ok) "أغلقت التطبيق" else "لم أستطع إغلاق التطبيق"
            }
        })
        val reply = router.handle(utterance) ?: return null
        if (reply.isNotBlank()) {
            VoiceEngine.speak(reply)
            DeviceControlService.log("أمر فوري (0-LLM): $utterance → $reply")
        } else DeviceControlService.log("أمر فوري (0-LLM): $utterance")
        return reply
    }
}
