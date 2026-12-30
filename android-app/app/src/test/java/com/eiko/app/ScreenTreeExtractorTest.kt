package com.eiko.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Eiko-Dive القسم 1 — اختبارات مستخرج شجرة الشاشة (طبقة نقية بلا أندرويد):
 * Set-of-Marks (الترقيم والأدوار والسقف) + بصمة الشاشة (التغير/الثبات) + سطر العلامة.
 */
class ScreenTreeExtractorTest {

    private fun element(
        id: Int, role: String = "button", label: String = "زر",
        x: Int = 100, y: Int = 200, click: Boolean = true,
        text: String = "", enabled: Boolean = true, editable: Boolean = false,
    ) = ScreenTreeExtractor.Element(
        nodeId = id, role = role, label = label, value = text,
        x = x, y = y, enabled = enabled,
        clickable = click, editable = editable, scrollable = false, password = false,
    )

    @Test
    fun `marks numbered from one and interactive only`() {
        val elements = listOf(
            element(10, role = "text", label = "عنوان", click = false),
            element(11, role = "button", label = "إرسال"),
            element(12, role = "field", label = "بحث", click = false, editable = true),
        )
        val marks = ScreenTreeExtractor.buildMarks(elements)
        // النص غير القابل للتفاعل لا يُرقَّم — يبقى الزر والحقل
        assertEquals(2, marks.size)
        assertEquals(1, marks[0].n)
        assertEquals(2, marks[1].n)
        assertEquals(11, marks[0].element.nodeId)
    }

    @Test
    fun `som budget caps the list`() {
        val elements = (1..100).map { element(it, label = "زر$it") }
        val marks = ScreenTreeExtractor.buildMarks(elements, budget = 40)
        assertEquals(40, marks.size)
        assertEquals(1, marks.first().n)
        assertEquals(40, marks.last().n)
    }

    @Test
    fun `roleOf infers roles from class and properties`() {
        assertEquals("field", ScreenTreeExtractor.roleOf("EditText", false, true, false, false))
        assertEquals("toggle", ScreenTreeExtractor.roleOf("CheckBox", true, false, true, false))
        assertEquals("list", ScreenTreeExtractor.roleOf("RecyclerView", false, false, false, true))
        assertEquals("text", ScreenTreeExtractor.roleOf("TextView", false, false, false, false))
        assertEquals("button", ScreenTreeExtractor.roleOf("android.widget.Button", true, false, false, false))
        assertEquals("image", ScreenTreeExtractor.roleOf("ImageView", true, false, false, false))
        assertEquals("link", ScreenTreeExtractor.roleOf("TextView", true, false, false, false))
    }

    @Test
    fun `mark line format matches model-facing compact form`() {
        val e = ScreenTreeExtractor.Element(
            nodeId = 7, role = "button", label = "إرسال", value = "",
            x = 540, y = 1200, enabled = false,
            clickable = true, editable = false, scrollable = false, password = false,
        )
        val line = ScreenTreeExtractor.markLine(ScreenTreeExtractor.Mark(3, e))
        assertEquals("#3 button \"إرسال\" (540, 1200) [disabled]", line)
    }

    @Test
    fun `signature stable for same screen and changes for edits`() {
        val a = listOf(element(1, label = "تفاحات"), element(2, label = "موز"))
        val b = listOf(element(1, label = "تفاحات"), element(2, label = "موز"))
        val c = listOf(element(1, label = "تفاحات"), element(2, label = "كرز"))
        val pkg = "com.example.app"
        val sigA = ScreenTreeExtractor.signature(a, pkg, keyboard = false)
        assertEquals(sigA, ScreenTreeExtractor.signature(b, pkg, keyboard = false))
        assertNotEquals(sigA, ScreenTreeExtractor.signature(c, pkg, keyboard = false))
        // فتح لوحة المفاتيح تغيّر معنوي
        assertNotEquals(sigA, ScreenTreeExtractor.signature(a, pkg, keyboard = true))
        // تغيّر التطبيق تغيّر معنوي
        assertNotEquals(sigA, ScreenTreeExtractor.signature(a, "com.other.app", keyboard = false))
        // تغيّر الإحداثيات (تمرير) تغيّر معنوي
        val d = listOf(element(1, label = "تفاحات", x = 100, y = 500), element(2, label = "موز"))
        assertNotEquals(sigA, ScreenTreeExtractor.signature(d, pkg, keyboard = false))
    }

    @Test
    fun `signature is 64 hex chars`() {
        val sig = ScreenTreeExtractor.signature(listOf(element(1)), "pkg", false)
        assertTrue(sig.length == 64 && sig.all { it in "0123456789abcdef" })
    }

    @Test
    fun `password values never leak into marks`() {
        val e = ScreenTreeExtractor.Element(
            nodeId = 5, role = "field", label = "كلمة المرور", value = "secret123",
            x = 10, y = 20, enabled = true,
            clickable = false, editable = true, scrollable = false, password = true,
        )
        val line = ScreenTreeExtractor.markLine(ScreenTreeExtractor.Mark(1, e))
        assertTrue(line.contains("password"))
        assertTrue(!line.contains("secret123"))
    }
}
