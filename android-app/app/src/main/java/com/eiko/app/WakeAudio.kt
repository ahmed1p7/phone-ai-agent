package com.eiko.app

/**
 * أدوات صوتية نقية لكلمة التنبيه (M3) — قابلة لاختبار الوحدات بلا أندرويد:
 * بناء ملف WAV من PCM خام + قياس جهارة النافذة (RMS) لكشف السكون.
 */
object WakeAudio {

    /** بناء ملف WAV كامل (ترويسة 44 بايت + البيانات) من PCM 16-بت أحادي القناة */
    fun buildWav(pcm: ByteArray, sampleRate: Int = 16000, channels: Int = 1, bitsPerSample: Int = 16): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val out = ByteArray(44 + pcm.size)

        fun le32(pos: Int, v: Int) { out[pos] = (v and 0xff).toByte(); out[pos+1] = ((v shr 8) and 0xff).toByte(); out[pos+2] = ((v shr 16) and 0xff).toByte(); out[pos+3] = ((v shr 24) and 0xff).toByte() }
        fun le16(pos: Int, v: Int) { out[pos] = (v and 0xff).toByte(); out[pos+1] = ((v shr 8) and 0xff).toByte() }

        // ترويسة RIFF
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        le32(4, 36 + pcm.size)                       // حجم الملف - 8
        "WAVE".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "fmt ".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        le32(16, 16)                                  // حجم القسم fmt
        le16(20, 1)                                   // PCM
        le16(22, channels)
        le32(24, sampleRate)
        le32(28, byteRate)
        le16(32, blockAlign)
        le16(34, bitsPerSample)
        "data".toByteArray(Charsets.US_ASCII).copyInto(out, 36)
        le32(40, pcm.size)
        pcm.copyInto(out, 44)
        return out
    }

    /**
     * الجهد الفعال (RMS) لعينات PCM 16-بت صغيرة-النهاية — مقياس جهارة الصوت.
     * يستخدم لحد السكون: rms أقل من العتبة لمدة متصلة = توقف الكلام.
     */
    fun rms16(buf: ByteArray, length: Int): Double {
        val n = length / 2
        if (n <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until n) {
            val lo = buf[2 * i].toInt() and 0xff
            val hi = buf[2 * i + 1].toByte().toInt()
            val s = (hi shl 8) or lo
            sum += (s * s).toDouble()
        }
        return kotlin.math.sqrt(sum / n)
    }

    // ================= الاستماع المستمر (بلا كلمة تنبيه) =================

    /** قرار قطّاعة الجملة: واصل التسجيل، سلّم الجملة، أو تجاهل (ضجيج) */
    enum class SegmentVerdict { RECORD, DELIVER, DROP }

    /**
     * قرار نهاية الجملة في وضع الاستماع المستمر (نقي — يُختبر بلا أندرويد).
     * يُقيَّم بعد كل نافذة قراءة (200ms):
     *  - وصل السكون المتصل للحد (1.5 ثانية) أو الحد الأقصى (8 ثوان):
     *    PCM كافٍ (≥ 0.5 ثانية صوت) → DELIVER، وإلا → DROP (نبضة ضجيج).
     *  - ما زلنا داخل الجملة → RECORD.
     * minBytes الافتراضي 16000 بايت = نصف ثانية عند 16kHz/16-بت أحادي.
     */
    fun segmentVerdict(totalMs: Long, silenceMs: Long, bytes: Int,
                       maxMs: Long = 8000, silenceStopMs: Long = 1500,
                       minBytes: Int = 16000): SegmentVerdict {
        if (silenceMs >= silenceStopMs || totalMs >= maxMs)
            return if (bytes >= minBytes) SegmentVerdict.DELIVER else SegmentVerdict.DROP
        return SegmentVerdict.RECORD
    }
}
