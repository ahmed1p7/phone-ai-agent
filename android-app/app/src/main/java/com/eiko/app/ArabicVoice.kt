package com.eiko.app

/**
 * (v4 — الصوت المحلي الكامل بأسلوب PhoneDive) — دوال نصية نقية بلا أي أندرويد:
 * تطبيع النص العربي، مطابقة كلمة التنبيه «يا إيكو»، وتجريدها من الجملة.
 *
 * لماذا: النموذج العربي (Vosk ar-mgb2) يفك الجملة حرةً بلا قائمة كلمات،
 * فنحتاج مطابقة «مرنة» لكلمة التنبيه لأن المتعرف قد يكتبها: ايكو / إيكو /
 * اييكو / ايكوو / eiko / aiko… — وكلها يجب أن توقظ إيكو، وكلها يجب أن
 * تُشال من نص الأمر قبل إرساله للوكيل (الوكيل يرى «افتح الكاميرا» فقط).
 *
 * قابل للاختبار على JVM بلا هاتف (ArabicVoiceTest) — كل المنطق هنا خالص.
 */
object ArabicVoice {

    // ================= التطبيع =================

    /**
     * تطبيع نص عربي/لاتيني للمطابقة:
     * ١) حذف التواشيم (fatha/damma/kasra/shadda/sukun…) والتطويل (ـ).
     * ٢) توحيد صور الألف (أ إ آ ٱ → ا) والياء (ى → ي) والتاء المربوطة (ة → ه).
     * ٣) الترقيم والرموز → مسافة (تفصل الكلمات الملتصقة).
     * ٤) اللاتيني صغير، والمسافات الزائدة مسافة واحدة.
     * لا يغيّر حروف المعنى — للمطابقة فقط، لا للنص المرسل للوكيل.
     */
    fun normalize(text: String): String {
        if (text.isEmpty()) return text
        val cleaned = StringBuilder(text.length)
        for (c in text) {
            // ١) تواشيم وتطويل — حذف مباشر
            if (c in '\u0610'..'\u061A' || c in '\u064B'..'\u065F' ||
                c == '\u0670' || c in '\u06D6'..'\u06ED' || c == '\u0640') continue
            // ٢+٣) توحيد الأشكال، والرموز تصير مسافة تفصل الكلمات
            val m = when (c) {
                'أ', 'إ', 'آ', 'ٱ' -> 'ا'
                'ى' -> 'ي'
                'ة' -> 'ه'
                'ؤ' -> 'و'
                'ئ' -> 'ي'
                '،', '؛', '؟', '٫', '٬', ',', '.', '!', ':', ';', '"', '\'',
                '(', ')', '[', ']', '{', '}', '«', '»', '—', '-', '_', '/',
                '\\', '*', '+', '#', '@', '$', '%', '&', '=', '<', '>', '~',
                '`', '|', '^', '\n', '\r', '\t' -> ' '
                else -> c
            }
            cleaned.append(m)
        }
        return cleaned.toString()
            .lowercase()
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim()
    }

    // ================= كلمة التنبيه =================

    /**
     * كل الصور المتوقعة لكلمة «إيكو» بعد التطبيع (متعرف عربي أو لاتيني).
     * «يا»/«hey» تُعامل نداءً منفصلاً — انظر CALL_PREFIXES.
     */
    val WAKE_ALIASES: List<String> = listOf(
        "ايكو", "اييكو", "ايكوو", "اييكوو", "اكيو", "ايكووي",
        "eiko", "eeko", "eko", "echo", "ayko", "aiko", "eico", "iko"
    )

    /** نداء يسبق الاسم (يا إيكو) — يُجرد مع كلمة التنبيه لا قبله كأمر */
    private val CALL_PREFIXES = setOf("يا", "hey", "ya", "oh", "هيا", "يو")

    /** مسافة ليفنشتاين بميزانية قصوى (بلا بناء المصفوفة إن فارق الطول كبير) */
    fun levenshtein(a: String, b: String, max: Int = 2): Int {
        if (a == b) return 0
        if (Math.abs(a.length - b.length) > max) return max + 1
        val lb = b.length
        var prev = IntArray(lb + 1) { it }
        var cur = IntArray(lb + 1)
        for (i in 1..a.length) {
            cur[0] = i
            val ca = a[i - 1]
            for (j in 1..lb) {
                val cost = if (ca == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[lb]
    }

    /** هل الكلمة تطابق كلمة التنبيه؟ (تام، أو فرق حرف واحد لطول ≥ ٤) */
    fun isWakeToken(token: String): Boolean {
        if (token.isEmpty()) return false
        for (alias in WAKE_ALIASES) {
            if (token == alias) return true
            if (alias.length >= 4 && token.length >= 3 &&
                levenshtein(token, alias, 1) <= 1) return true
        }
        return false
    }

    /** هل الجملة تحوي كلمة تنبيه؟ (يطبع المتعرف العربي جزئية نصية أثناء الكلام) */
    fun containsWakeWord(text: String): Boolean {
        val norm = normalize(text)
        if (norm.isEmpty()) return false
        for (tok in norm.split(' ')) {
            if (isWakeToken(tok)) return true
        }
        return false
    }

    /**
     * جرد كلمة التنبيه (والنداء قبلها: «يا»/«hey») من الجملة وإرجاع الأمر صافياً.
     * «يا إيكو افتح الكاميرا» → «افتح الكاميرا». جملة تنبيه فقط → نص فارغ.
     * المطابقة على الكلمات المطبّعة، لكن **النص المُرجَّع بالكلمات الأصلية**
     * (لا نلوّث الأمر للمستخدم — «على» تبقى «على» لا «علي») — نقية ومتكررة.
     */
    fun stripWakeWords(text: String): String {
        val raw = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (raw.isEmpty()) return ""
        val norm = raw.map { normalize(it) }
        val out = ArrayList<String>(raw.size)
        var i = 0
        while (i < raw.size) {
            if (isWakeToken(norm[i])) { i++; continue }
            // نداء متلو بكلمة تنبيه (يا إيكو / hey eiko) — يُجرد معها دفعة واحدة
            if (norm[i] in CALL_PREFIXES && i + 1 < norm.size && isWakeToken(norm[i + 1])) {
                i += 2; continue
            }
            out.add(raw[i]); i++
        }
        return out.joinToString(" ").trim()
    }

    /**
     * القرار النهائي: هل يُرسل هذا النص للوكيل كأمر؟ (نقية — مختبرة)
     * فارغ، أو كلمة تنبيه وحدها، أو رقم وحده → لا. كلمات قصيرة حقيقية
     * («شغل»، «توقف») تمر — الوكيل يفهمها، والمسؤولية عليه هو.
     */
    fun isCommandWorthSending(text: String): Boolean {
        val cmd = stripWakeWords(text)
        if (cmd.length < 2) return false
        if (cmd.all { it in '٠'..'٩' || it in '0'..'9' }) return false   // أرقام وحدها ليست أمراً
        return true
    }

    /** النص الصافي للأمر — فارغ إن لم يستحق الإرسال */
    fun extractCommand(text: String): String =
        if (isCommandWorthSending(text)) stripWakeWords(text) else ""
}
