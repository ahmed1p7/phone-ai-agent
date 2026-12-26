package com.eiko.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v3 — اختبارات مالك الميكروفون الوحيد (JVM خالص — بلا أندرويد):
 * تغطي: جلسة Termux توقف استماع التطبيق، الاستئناف بعد الخروج،
 * بطارية/مكالمة، وتمثيل المالك الصريح.
 * (نفس أسلوب ContinuousSegmentTest — قرار نقي مختبر)
 */
class MicOwnerTest {

    @Test
    fun `app listens when enabled and idle`() {
        MicOwner.onTermuxSessionEnd()
        assertTrue(MicOwner.shouldAppListen(appEnabled = true, batteryLow = false, onCall = false))
        assertEquals("app", MicOwner.owner(appListening = true))
    }

    @Test
    fun `termux session stops app listening`() {
        MicOwner.onTermuxSessionEnd()
        MicOwner.onTermuxSessionStart()
        assertFalse(MicOwner.shouldAppListen(true, batteryLow = false, onCall = false))
        assertEquals("termux", MicOwner.owner(appListening = true))
        // مالك واحد فقط — حتى لو كان التطبيق «مفعلاً» من الإعدادات
        assertEquals("termux", MicOwner.owner(appListening = false))
    }

    @Test
    fun `resume restores app listening`() {
        MicOwner.onTermuxSessionStart()
        MicOwner.onTermuxSessionEnd()
        assertTrue(MicOwner.shouldAppListen(true, batteryLow = false, onCall = false))
        assertEquals("app", MicOwner.owner(appListening = true))
    }

    @Test
    fun `battery low or call pause app listening`() {
        MicOwner.onTermuxSessionEnd()
        assertFalse(MicOwner.shouldAppListen(true, batteryLow = true, onCall = false))
        assertFalse(MicOwner.shouldAppListen(true, batteryLow = false, onCall = true))
    }

    @Test
    fun `nobody owns mic when app disabled and no session`() {
        MicOwner.onTermuxSessionEnd()
        assertFalse(MicOwner.shouldAppListen(appEnabled = false, batteryLow = false, onCall = false))
        assertNull(MicOwner.owner(appListening = false))
    }

    @Test
    fun `termux session survives app disabled`() {
        // الجلسة الصوتية للوكيل وإن كان استماع التطبيق مطفأً من الأساس
        MicOwner.onTermuxSessionStart()
        assertEquals("termux", MicOwner.owner(appListening = false))
        MicOwner.onTermuxSessionEnd()
        assertNull(MicOwner.owner(appListening = false))
    }
}
