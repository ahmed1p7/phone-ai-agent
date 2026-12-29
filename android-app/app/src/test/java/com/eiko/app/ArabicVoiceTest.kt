package com.eiko.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * (v4) اختبارات JVM خالصة لمنطق الصوت العربي المحلي (ArabicVoice) —
 * بلا هاتف ولا أندرويد: التطبيع، مطابقة كلمة التنبيه بمرونة أخطاء المتعرف،
 * جرد التنبيه من الجملة، وقرار إرسال الأمر. هذه هي البوابة التي تضمن
 * أن «يا إيكو» بكل صورها توقظ إيكو وأن الوكيل لا يرى كلمة التنبيه أبداً.
 */
class ArabicVoiceTest {

    // ================= التطبيع =================

    @Test fun normalize_stripsDiacritics() {
        assertEquals("يا ايكو", ArabicVoice.normalize("يَا إيكُو"))
        assertEquals("يا ايكو", ArabicVoice.normalize("يـا إيـكـو"))          // تطويل
    }

    @Test fun normalize_unifiesAlefYaTaForms() {
        assertEquals("الاكرام", ArabicVoice.normalize("ألإكرآم"))
        assertEquals("علي الهدي", ArabicVoice.normalize("على الهدى"))
        assertEquals("شاشه", ArabicVoice.normalize("شاشة"))                   // ة→ه
    }

    @Test fun normalize_lowercasesLatinAndSplitsPunctuation() {
        assertEquals("eiko open camera", ArabicVoice.normalize("EIKO, Open-Camera!"))
        assertEquals("مرحبا", ArabicVoice.normalize("  مرحبا   \n"))          // مسافات زائدة
    }

    // ================= كلمة التنبيه =================

    @Test fun wakeAliases_exactArabicForms() {
        for (w in listOf("ايكو", "إيكو", "اييكو", "ايكوو", "أيكو", "آيكو", "ايكووو"))
            assertTrue("يجب أن يوقظ: $w", ArabicVoice.isWakeToken(
                ArabicVoice.normalize(w)))
    }

    @Test fun wakeAliases_exactLatinForms() {
        for (w in listOf("eiko", "Eiko", "EIKO", "echo", "aiko", "ayko", "eko"))
            assertTrue("يجب أن يوقظ: $w", ArabicVoice.isWakeToken(
                ArabicVoice.normalize(w)))
    }

    @Test fun wakeAliases_fuzzyOneLetterDifference() {
        // متعرف عربي يخطئ حرفاً واحداً — لا نفقدها
        assertTrue(ArabicVoice.isWakeToken(ArabicVoice.normalize("ايكوي")))   // زيادة ياء
        assertTrue(ArabicVoice.isWakeToken(ArabicVoice.normalize("ايكوا")))   // ألف زائدة
        assertTrue(ArabicVoice.isWakeToken(ArabicVoice.normalize("ايك")))     // نقص واو
        assertTrue(ArabicVoice.isWakeToken(ArabicVoice.normalize("eikoo")))   // لاتيني مكرر
    }

    @Test fun wakeAliases_rejectsOrdinaryWords() {
        for (w in listOf("البيت", "كيف", "وين", "شلون", "افتح", "كاميرا", "hello", "مرحبا"))
            assertFalse("لا يجب أن يوقظ: $w", ArabicVoice.isWakeToken(
                ArabicVoice.normalize(w)))
    }

    @Test fun containsWakeWord_inSentence() {
        assertTrue(ArabicVoice.containsWakeWord("يا إيكو افتح الكاميرا"))
        assertTrue(ArabicVoice.containsWakeWord("ايكو شلونك اليوم"))
        assertTrue(ArabicVoice.containsWakeWord("hello eiko"))
        assertFalse(ArabicVoice.containsWakeWord("افتح الكاميرا من فضلك"))
        assertFalse(ArabicVoice.containsWakeWord(""))
    }

    // ================= الجرد =================

    @Test fun stripWake_leavesCommandClean() {
        assertEquals("افتح الكاميرا", ArabicVoice.stripWakeWords("يا إيكو افتح الكاميرا"))
        assertEquals("افتح الكاميرا", ArabicVoice.stripWakeWords("إيكو افتح الكاميرا"))
        assertEquals("شغّل الموسيقى", ArabicVoice.stripWakeWords("يا اييكو شغّل الموسيقى"))
        assertEquals("اتصل على خالد", ArabicVoice.stripWakeWords("hey eiko اتصل على خالد"))
    }

    @Test fun stripWake_onlyWakeIsEmpty() {
        assertEquals("", ArabicVoice.stripWakeWords("يا إيكو"))
        assertEquals("", ArabicVoice.stripWakeWords("ايكو"))
        assertEquals("", ArabicVoice.stripWakeWords("  "))
    }

    @Test fun stripWake_keepsHeyWhenNoWakeFollows() {
        // «يا» أداة نداء عادية لأمر مثل «يا خالد اتصل» — تبقى في نص الأمر
        assertEquals("يا خالد اتصل", ArabicVoice.stripWakeWords("يا خالد اتصل"))
    }

    @Test fun stripWake_idempotent() {
        val once = ArabicVoice.stripWakeWords("يا إيكو افتح واتساب ثم ابعث لسالم")
        assertEquals(once, ArabicVoice.stripWakeWords(once))
    }

    // ================= قرار الإرسال =================

    @Test fun extractCommand_sendsCleanCommand() {
        assertEquals("افتح الكاميرا", ArabicVoice.extractCommand("يا إيكو افتح الكاميرا"))
        // الجرد يحفظ كلمات الأمر الأصلية (بلا تطبيع يلوّث المعنى: «على» لا تصير «علي»)
        assertEquals("شنو على الشاشة؟", ArabicVoice.extractCommand("ايكو شنو على الشاشة؟"))
        assertEquals("اتصل على خالد", ArabicVoice.extractCommand("hey eiko اتصل على خالد"))
    }

    @Test fun extractCommand_rejectsWakeOnlyAndNoise() {
        assertEquals("", ArabicVoice.extractCommand("يا ايكو"))
        assertEquals("", ArabicVoice.extractCommand("ايكوو"))
        assertEquals("", ArabicVoice.extractCommand("ا"))
        assertEquals("", ArabicVoice.extractCommand("555"))        // أرقام وحدها
        assertEquals("", ArabicVoice.extractCommand(""))
    }

    @Test fun isCommandWorthSending_numbersInCommandStillCount() {
        // «اتصل على ٥٥» — فيه أرقام لكنه أمر حقيقي
        assertTrue(ArabicVoice.isCommandWorthSending("اتصل على ٥٥"))
    }
}
