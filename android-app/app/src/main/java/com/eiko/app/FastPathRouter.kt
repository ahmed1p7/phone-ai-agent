package com.eiko.app

/**
 * Eiko-Dive 1.2 — المسار السريع (0-LLM): أوامر فورية تُنفَّذ محلياً بلا نموذج:
 * توقف / انتظر / تابع / اسكت / ما الذي تفعله / أغلق هذا التطبيق.
 * المطابقة بعد تطبيع عربي كامل (تشكيل، توحيد الألف والياء والتاء المربوطة،
 * إزالة التطويل وعلامات الترقيم). المنطق نقية فتُختبر على JVM.
 */
class FastPathRouter(private val actions: Actions) {

    interface Actions {
        fun stopTask(): String
        fun pauseTask(): String
        fun resumeTask(): String
        fun silence(): String
        fun currentActivity(): String
        fun closeForegroundApp(): String
    }

    enum class Command { NONE, STOP_TASK, PAUSE_TASK, RESUME_TASK, SILENCE, WHAT_ARE_YOU_DOING, CLOSE_CURRENT_APP }
    data class Match(val command: Command, val phrase: String)

    fun match(utterance: String): Match? {
        val text = normalize(utterance)
        if (text.isEmpty()) return null
        for ((command, phrases) in PHRASES) {
            for (phrase in phrases) {
                val p = normalize(phrase)
                if (text == p || (p.length > 3 && text.contains(p))) return Match(command, phrase)
            }
        }
        return null
    }

    fun handle(utterance: String): String? {
        val m = match(utterance) ?: return null
        return when (m.command) {
            Command.STOP_TASK -> actions.stopTask()
            Command.PAUSE_TASK -> actions.pauseTask()
            Command.RESUME_TASK -> actions.resumeTask()
            Command.SILENCE -> actions.silence()
            Command.WHAT_ARE_YOU_DOING -> actions.currentActivity()
            Command.CLOSE_CURRENT_APP -> actions.closeForegroundApp()
            Command.NONE -> null
        }
    }

    companion object {
        val PHRASES: List<Pair<Command, List<String>>> = listOf(
            Command.STOP_TASK to listOf("توقف", "توقف الآن", "وقف", "اكفى", "اكف", "بس", "كفى", "stop"),
            Command.PAUSE_TASK to listOf("انتظر", "استنى", "استني", "مهلا", "wait", "pause"),
            Command.RESUME_TASK to listOf("تابع", "كمّل", "كمل", "أكمل", "استمر", "واصل", "resume", "continue"),
            Command.SILENCE to listOf("اسكت", "اصمت", "صمت", "hush", "quiet", "silence"),
            Command.WHAT_ARE_YOU_DOING to listOf("ما الذي تفعله", "ماذا تفعل", "وش تسوي", "what are you doing"),
            Command.CLOSE_CURRENT_APP to listOf("أغلق هذا التطبيق", "اقفل هذا التطبيق", "أغلق التطبيق", "close this app"),
        )

        fun normalize(text: String): String {
            if (text.isEmpty()) return ""
            val sb = StringBuilder(text.length)
            for (ch in text) {
                when {
                    ch == '\u064B' || ch == '\u064C' || ch == '\u064D' || ch == '\u064E' ||
                            ch == '\u064F' || ch == '\u0650' || ch == '\u0651' || ch == '\u0652' ||
                            ch == '\u0653' || ch == '\u0654' || ch == '\u0655' || ch == '\u0656' ||
                            ch == '\u0670' -> continue
                    ch == '\u0640' -> continue
                    ch == 'أ' || ch == 'إ' || ch == 'آ' || ch == 'ٱ' -> sb.append('ا')
                    ch == 'ى' -> sb.append('ي')
                    ch == 'ة' -> sb.append('ه')
                    ch.isLetterOrDigit() -> sb.append(ch)
                    ch == ' ' -> sb.append(' ')
                }
            }
            return sb.toString().trim().replace(Regex("\\s+"), " ")
        }
    }
}
