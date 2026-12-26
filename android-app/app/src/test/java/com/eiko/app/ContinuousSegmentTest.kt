package com.eiko.app

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * قرار قطّاعة الجملة في وضع الاستماع المستمر (بلا كلمة تنبيه) — نقي بلا أندرويد:
 * نفس الحدود التي تعمل عليها الخدمة (سكون 1.5 ث، حد أقصى 8 ث، ≥ 0.5 ث صوت).
 */
class ContinuousSegmentTest {

    // ---------- داخل الجملة: واصل التسجيل ----------

    @Test fun recordsWhileShortSilence() {
        assertEquals(WakeAudio.SegmentVerdict.RECORD,
            WakeAudio.segmentVerdict(1000, 500, 32000))
    }

    @Test fun recordsFreshSpeech() {
        assertEquals(WakeAudio.SegmentVerdict.RECORD,
            WakeAudio.segmentVerdict(400, 0, 12800))
    }

    // ---------- نهاية الجملة: سكون متصل ----------

    @Test fun deliversOnSilenceStopWithEnoughSpeech() {
        // ثانيتان صوت (64000 بايت) ثم 1.5 ث سكون
        assertEquals(WakeAudio.SegmentVerdict.DELIVER,
            WakeAudio.segmentVerdict(2000, 1500, 64000))
    }

    @Test fun silenceStopBelowHalfSecondDrops() {
        // نبضة قصيرة (0.25 ث) ثم سكون — ضجيج لا جملة
        assertEquals(WakeAudio.SegmentVerdict.DROP,
            WakeAudio.segmentVerdict(400, 1500, 8000))
    }

    // ---------- الحد الأقصى (8 ث) ----------

    @Test fun maxReachedWithEnoughBytesDelivers() {
        assertEquals(WakeAudio.SegmentVerdict.DELIVER,
            WakeAudio.segmentVerdict(8000, 0, 256000))
    }

    @Test fun dropsNoiseBelowHalfSecondAtMax() {
        assertEquals(WakeAudio.SegmentVerdict.DROP,
            WakeAudio.segmentVerdict(8000, 0, 15999))
    }

    // ---------- حدود فاصلة ----------

    @Test fun exactlyHalfSecondDelivers() {
        assertEquals(WakeAudio.SegmentVerdict.DELIVER,
            WakeAudio.segmentVerdict(3000, 1500, 16000))
    }

    @Test fun exactlySilenceLimitStillRecords() {
        // 1499ms سكون: ما زلنا داخل الجملة
        assertEquals(WakeAudio.SegmentVerdict.RECORD,
            WakeAudio.segmentVerdict(3000, 1499, 64000))
    }
}
