package com.eiko.app

import org.json.JSONArray
import java.security.MessageDigest

/**
 * Eiko-Dive القسم 1 — مستخرج شجرة الشاشة (الطبقة النقية بلا أندرويد):
 *
 * 1) Set-of-Marks: ترقيم العناصر القابلة للتفاعل (#1، #2، …) مع دورها ونصها
 *    وإحداثياتها وحالتها — بدل إرسال شجرة XML ضخمة للنموذج، نرسل قائمة مرقمة
 *    مضغوطة فيختار النموذج «#3» فيُنفَّذ النقر على العنصر نفسه.
 *    (نفس أسلوب PhoneDive: Set-of-Marks #N)
 *
 * 2) screen_signature: بصمة SHA-256 تتغير عند أي تغيّر معنوي في الشاشة
 *    (الحزمة، لوحة المفاتيح، نصوص العناصر، قيم الحقول، المواضع، الحالات).
 *    تستخدمها settle_detector في بايثون لانتظار استقرار الشاشة بدل sleep ثابت.
 *
 * 3) سطر علامة واحد: "#3 button \"إرسال\" (540, 1200) [disabled]"
 *
 * المنطق كله نقية (أدخل → أخرج) فيمكن اختباره على JVM بلا جهاز.
 * الجسر إلى JSONArray يبقى رقيقاً في أسفل الملف (يستدعيه DeviceControlService).
 */
object ScreenTreeExtractor {

    /** الحد الافتراضي لعدد العلامات في القائمة (الباقي يُتجاهل منظم الأولوية نفسها) */
    const val DEFAULT_SOM_BUDGET = 40

    /** عنصر قابل للترقيم — نسخة نقية من سطر ui_tree */
    data class Element(
        val nodeId: Int,        // معرف العنصر في nodes (للنقر عبر click_node)
        val role: String,       // button | field | toggle | link | image | text | list
        val label: String,      // نص العنصر أو وصفه (الأقصر منهما غير الفارغ)
        val value: String,      // نص الحقل (فارغ دائماً لكلمات المرور)
        val x: Int,
        val y: Int,
        val enabled: Boolean = true,
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val scrollable: Boolean = false,
        val password: Boolean = false,
    ) {
        /** أعلام الحالة بين أقواس مربعة: [disabled] [scrollable] … */
        val flags: List<String>
            get() = buildList {
                if (!enabled) add("disabled")
                if (scrollable) add("scrollable")
                if (password) add("password")
            }
    }

    /** العلامة المرقمة: عنصر + رقمه #n */
    data class Mark(val n: Int, val element: Element)

    /**
     * استدلال الدور من صنف الواجهة وخصائصها — لغة علامات موحدة للنموذج
     * بدل أسماء أصناف أندرويد الطويلة.
     */
    fun roleOf(cls: String, clickable: Boolean, editable: Boolean,
               checkable: Boolean, scrollable: Boolean): String = when {
        editable -> "field"
        checkable -> "toggle"
        scrollable -> "list"
        !clickable -> "text"
        else -> when {
            cls.contains("Button", ignoreCase = true) -> "button"
            cls.contains("ImageView", ignoreCase = true) -> "image"
            cls.contains("TextView", ignoreCase = true) -> "link"
            cls.contains("Tab", ignoreCase = true) -> "tab"
            else -> "button"
        }
    }

    /**
     * بناء قائمة العلامات: العناصر القابلة للتفاعل فقط (نقر/كتابة/تبديل/تمرير)
     * مرقمة من 1 — مع سقف budget حتى لا يتضخم سياق النموذج.
     * العناصر غير القابلة للتفاعل لا تُرقَّم (تصل للنموذج عبر نصوص الشاشة فقط).
     */
    fun buildMarks(elements: List<Element>, budget: Int = DEFAULT_SOM_BUDGET): List<Mark> {
        val interactive = elements.filter {
            it.clickable || it.editable || it.scrollable
        }
        return interactive.take(budget.coerceAtLeast(1)).mapIndexed { idx, e -> Mark(idx + 1, e) }
    }

    /**
     * بصمة الشاشة: SHA-256 على تسلسل مضغوط من الحقول المعنوية.
     * تتغير إذا تغيّر: التطبيق، فتح/إغلاق لوحة المفاتيح، أو أي عنصر
     * (نصه/قيمته/موضعه/حالته). لا تتغير عند حركات عابرة بلا أثر نصي.
     */
    fun signature(elements: List<Element>, pkg: String, keyboard: Boolean): String {
        val sb = StringBuilder(pkg).append('|').append(if (keyboard) "kb" else "-").append('|')
        for (e in elements) {
            sb.append(e.nodeId).append(':')
                .append(e.role).append(':')
                .append(e.label).append('=')
                .append(if (e.password) "***" else e.value).append('@')
                .append(e.x).append(',').append(e.y).append(';')
                .append(if (e.enabled) "1" else "0")
                .append(if (e.clickable) "c" else "")
                .append(if (e.editable) "e" else "")
                .append(if (e.scrollable) "s" else "")
                .append('|')
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sb.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** سطر علامة واحد بالصيغة المضغوطة التي يقرؤها النموذج المحلي */
    fun markLine(mark: Mark): String {
        val e = mark.element
        val sb = StringBuilder("#").append(mark.n).append(' ').append(e.role)
        if (e.label.isNotEmpty()) sb.append(" \"").append(e.label.replace("\"", "'")).append('"')
        // حجب قيم كلمات المرور من سطر العلامة دائماً — لا تعتمد على نداء الجسر
        if (e.value.isNotEmpty() && !e.password) sb.append(" = \"").append(e.value.replace("\"", "'")).append('"')
        sb.append(" (").append(e.x).append(", ").append(e.y).append(')')
        for (f in e.flags) sb.append(" [").append(f).append(']')
        return sb.toString()
    }

    // ==================== جسر JSON (رقيق — يستدعيه DeviceControlService) ====================

    /**
     * تحويل قائمة nodes (الشجرة الكاملة من buildScreenJson) إلى عناصر نقية.
     * يقرأ فقط الحقول التي كتبها walkNode: id, cls, text, desc, c, enabled,
     * clickable, editable, scrollable, checkable, password.
     */
    fun fromNodes(nodes: JSONArray): List<Element> {
        val out = ArrayList<Element>(nodes.length())
        for (i in 0 until nodes.length()) {
            val o = nodes.optJSONObject(i) ?: continue
            val text = o.optString("text", "")
            val desc = o.optString("desc", "")
            val c = o.optJSONArray("c") ?: continue
            val label = when {
                text.isNotEmpty() && desc.isNotEmpty() -> if (text.length <= desc.length) text else desc
                text.isNotEmpty() -> text
                else -> desc
            }
            out.add(
                Element(
                    nodeId = o.optInt("id", 0),
                    role = roleOf(
                        o.optString("cls", ""),
                        o.optBoolean("clickable", false),
                        o.optBoolean("editable", false),
                        o.optBoolean("checkable", false),
                        o.optBoolean("scrollable", false),
                    ),
                    label = label.take(80),
                    value = if (o.optBoolean("password", false)) "" else o.optString("text", "").take(60),
                    x = c.optInt(0, 0),
                    y = c.optInt(1, 0),
                    enabled = o.optBoolean("enabled", true),
                    clickable = o.optBoolean("clickable", false),
                    editable = o.optBoolean("editable", false),
                    scrollable = o.optBoolean("scrollable", false),
                    password = o.optBoolean("password", false),
                )
            )
        }
        return out
    }

    /** العلامات كـ JSONArray (تكتب som في JSON الشاشة) — لكل علامة:
     *  {n, id, role, label, value, x, y, flags[]} */
    fun somJson(marks: List<Mark>): JSONArray {
        val arr = JSONArray()
        for (m in marks) {
            val e = m.element
            arr.put(
                org.json.JSONObject()
                    .put("n", m.n)
                    .put("id", e.nodeId)
                    .put("role", e.role)
                    .put("label", e.label)
                    .put("value", e.value)
                    .put("x", e.x)
                    .put("y", e.y)
                    .put("flags", org.json.JSONArray(e.flags))
            )
        }
        return arr
    }
}
