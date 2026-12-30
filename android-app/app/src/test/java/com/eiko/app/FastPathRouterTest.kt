package com.eiko.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Eiko-Dive 1.2 — اختبارات المسار السريع (0-LLM): الأوامر الفورية الستة
 * تُطابَق محلياً بعد تطبيع عربي كامل، والنص غير الأمر يرجع null، والتوزيع
 * يصل للإجراء الصحيح. منطق نقي بلا أندرويد.
 */
class FastPathRouterTest {

    private class RecordingActions : FastPathRouter.Actions {
        val calls = mutableListOf<String>()
        override fun stopTask(): String { calls += "stop"; return "تم إيقاف المهمة" }
        override fun pauseTask(): String { calls += "pause"; return "تم الإيقاف المؤقت" }
        override fun resumeTask(): String { calls += "resume"; return "تمت المتابعة" }
        override fun silence(): String { calls += "silence"; return "تم الصمت" }
        override fun currentActivity(): String { calls += "activity"; return "أنا أراجع الشاشة" }
        override fun closeForegroundApp(): String { calls += "close"; return "تم إغلاق التطبيق" }
    }

    private val actions = RecordingActions()
    private val router = FastPathRouter(actions)

    @Test
    fun `normalize strips diacritics unifies alef and ya and drops punctuation`() {
        assertEquals("توقف", FastPathRouter.normalize("تَوَقَّف!"))
        assertEquals("احمد", FastPathRouter.normalize("أحمد"))
        assertEquals("موسي", FastPathRouter.normalize("موسى"))
        assertEquals("تابع", FastPathRouter.normalize("تابــع"))
    }

    @Test
    fun `six instant commands match their arabic phrases`() {
        assertEquals(FastPathRouter.Command.STOP_TASK, router.match("توقف")?.command)
        assertEquals(FastPathRouter.Command.PAUSE_TASK, router.match("انتظر")?.command)
        assertEquals(FastPathRouter.Command.RESUME_TASK, router.match("تابع")?.command)
        assertEquals(FastPathRouter.Command.SILENCE, router.match("اسكت")?.command)
        assertEquals(FastPathRouter.Command.WHAT_ARE_YOU_DOING, router.match("ماذا تفعل")?.command)
        assertEquals(FastPathRouter.Command.CLOSE_CURRENT_APP, router.match("أغلق هذا التطبيق")?.command)
    }

    @Test
    fun `commands match inside longer sentences after normalization`() {
        assertEquals(FastPathRouter.Command.STOP_TASK, router.match("أرجوك توقف الآن")?.command)
        assertEquals(FastPathRouter.Command.SILENCE, router.match("اسكت من فضلك")?.command)
    }

    @Test
    fun `non command utterance returns null and dispatches nothing`() {
        assertNull(router.match("افتح الكاميرا"))
        assertNull(router.match(""))
        assertNull(router.handle("أرسل رسالة إلى أحمد"))
        assertEquals(0, actions.calls.size)
    }

    @Test
    fun `handle dispatches exactly one action`() {
        assertEquals("تم إيقاف المهمة", router.handle("توقف"))
        assertEquals(listOf("stop"), actions.calls)
        assertEquals("أنا أراجع الشاشة", router.handle("ما الذي تفعله"))
        assertEquals(listOf("stop", "activity"), actions.calls)
    }
}
