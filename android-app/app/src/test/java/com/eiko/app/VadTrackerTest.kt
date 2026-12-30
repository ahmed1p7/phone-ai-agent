package com.eiko.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Eiko-Dive 1.1 — اختبارات متتبع VAD: منطق النوافذ (512 عيّنة = 32ms)
 * بلا ONNX ولا أندرويد: بداية الكلام بعد نافذتين فوق العتبة، نهايته بعد
 * 8 نوافذ هدوء، عدّادا الملي ثانية، وإعادة الضبط.
 */
class VadTrackerTest {

    /** كاشف وهمي يرجع احتمالاً ثابتاً يحدده الاختبار. */
    private class FakeVad(var p: Float) : VadDetector {
        override val name: String = "fake"
        var resets = 0
        override fun reset() { resets++ }
        override fun probability(pcm: ShortArray): Float = p
    }

    private fun chunk(samples: Int) = ShortArray(samples) { 100.toShort() }

    @Test
    fun `speech starts after two windows above enter threshold`() {
        val tracker = VadTracker(FakeVad(0.9f), enterThreshold = 0.55f, enterWindows = 2)
        assertEquals(VadTracker.Event.NONE, tracker.feed(chunk(512), 0, 512))
        assertEquals(VadTracker.Event.SPEECH_START, tracker.feed(chunk(512), 0, 512))
        assertTrue(tracker.speaking)
    }

    @Test
    fun `speech ends after eight quiet windows`() {
        val vad = FakeVad(0.9f)
        val tracker = VadTracker(vad, enterThreshold = 0.55f, exitThreshold = 0.35f, exitWindows = 8)
        tracker.feed(chunk(1024), 0, 1024) // بداية الكلام
        assertTrue(tracker.speaking)
        vad.p = 0.1f
        var event = VadTracker.Event.NONE
        for (i in 0 until 8) {
            event = tracker.feed(chunk(512), 0, 512)
        }
        assertEquals(VadTracker.Event.SPEECH_END, event)
        assertFalse(tracker.speaking)
    }

    @Test
    fun `a single loud window does not start speech`() {
        val vad = FakeVad(0.1f)
        val tracker = VadTracker(vad, enterThreshold = 0.55f, enterWindows = 2)
        vad.p = 0.9f
        assertEquals(VadTracker.Event.NONE, tracker.feed(chunk(512), 0, 512))
        vad.p = 0.1f
        assertEquals(VadTracker.Event.NONE, tracker.feed(chunk(512), 0, 512))
        assertFalse(tracker.speaking)
    }

    @Test
    fun `millisecond counters track speech and silence`() {
        val vad = FakeVad(0.1f)
        val tracker = VadTracker(vad, enterThreshold = 0.55f, exitThreshold = 0.35f)
        tracker.feed(chunk(512), 0, 512)   // نافذة هدوء قبل الكلام
        assertEquals(32L, tracker.silenceMs)
        vad.p = 0.9f
        tracker.feed(chunk(1024), 0, 1024) // بداية الكلام (صفر العدادات)
        tracker.feed(chunk(512), 0, 512)   // 32ms كلام
        assertEquals(32L, tracker.speechMs)
        assertEquals(0L, tracker.silenceMs)
        assertEquals(0.9f, tracker.lastProbability, 0.0001f)
    }

    @Test
    fun `reset clears state and resets the detector`() {
        val vad = FakeVad(0.9f)
        val tracker = VadTracker(vad, enterThreshold = 0.55f)
        tracker.feed(chunk(1024), 0, 1024)
        assertTrue(tracker.speaking)
        tracker.reset()
        assertFalse(tracker.speaking)
        assertEquals(0L, tracker.speechMs)
        assertEquals(0L, tracker.silenceMs)
        assertEquals(0f, tracker.lastProbability, 0.0001f)
        assertEquals(1, vad.resets)
        assertEquals("fake", tracker.detectorName)
    }
}
