package com.eiko.app

/**
 * v3 — مالك الميكروفون الوحيد بين تطبيق إيكو والوكيل في Termux.
 *
 * القاعدة: الميكروفون جهاز واحد — إما التطبيق أو جلسة Termux الصوتية،
 * لا الاثنان معاً. عند بدء جلسة صوتية في Termux (‏--listen) يطلب الوكيل من
 * التطبيق إيقاف خدمة الاستماع مؤقتاً (POST /wake {"action":"pause"})، وعند
 * خروجه يستعيدها (resume) تلقائياً. قبل أي استدعاء لـ termux-speech-to-text
 * يفحص الوكيل الطرف المقابل فلا يتنازع مع التطبيق على الميكروفون.
 *
 * هذا الصنف عمداً بلا أي استيراد أندرويد — منطق قرار قابل للاختبار
 * على JVM (MicOwnerTest) مثل WakeAudio.segmentVerdict.
 */
object MicOwner {

    /** جلسة Termux الصوتية جارية الآن؟ (يضبطها الوكيل عبر /wake pause|resume) */
    @Volatile
    var termuxSession: Boolean = false
        private set

    /** الوكيل بدأ جلسة صوتية — التطبيق يحرر الميكروفون */
    fun onTermuxSessionStart() {
        termuxSession = true
    }

    /** انتهت جلسة الوكيل — التطبيق يستعيد الميكروفون إن كان مفعلاً */
    fun onTermuxSessionEnd() {
        termuxSession = false
    }

    /**
     * هل يستمع التطبيق الآن؟ (قرار نقي — المدخلات من حالات الجهاز)
     * @param appEnabled الوضع مفعّل من إعدادات المستخدم
     * @param batteryLow البطارية تحت الحد (نوقف الاستماع للتوفير)
     * @param onCall مكالمة هاتفية جارية (لا نسمع مكالمتك)
     */
    fun shouldAppListen(appEnabled: Boolean, batteryLow: Boolean, onCall: Boolean): Boolean =
        appEnabled && !batteryLow && !onCall && !termuxSession

    /**
     * من يملك الميكروفون الآن؟ "termux" | "app" | null (لا أحد)
     * (تُعرض في statusJson و /health فيعرف كل طرف حالته قبل طلب الميكروفون)
     */
    fun owner(appListening: Boolean): String? = when {
        termuxSession -> "termux"
        appListening -> "app"
        else -> null
    }
}
