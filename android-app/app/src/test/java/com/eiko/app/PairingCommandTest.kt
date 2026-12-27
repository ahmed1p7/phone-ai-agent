package com.eiko.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * اختبارات الميزة 1 — أمر الإقران الكامل (منطق نقي بلا أندرويد):
 * القالب ثابت، الرمز وحده يُدمج فيه، والأمر يشمل التثبيت و .env و --connect.
 */
class PairingCommandTest {

    @Test fun commandContainsTheTokenVerbatim() {
        val token = "a".repeat(64)
        val cmd = PairingCommand.build(token)
        assertTrue("الرمز يجب أن يظهر حرفياً في الأمر", cmd.contains(token))
    }

    @Test fun commandInstallsPythonWritesEnvThenConnects() {
        val cmd = PairingCommand.build("0".repeat(64))
        // الترتيب: تثبيت بايثون ثم cd ثم كتابة .env ثم --connect
        val pkg = cmd.indexOf("pkg install -y python")
        val cd = cmd.indexOf("cd ~/eiko/termux")
        val env = cmd.indexOf("echo \"EIKO_TOKEN=")
        val connect = cmd.indexOf("python eiko.py --connect")
        assertTrue(pkg == 0)
        assertTrue(cd > pkg)
        assertTrue(env > cd)
        assertTrue(connect > env)
    }

    @Test fun commandClonesTheRepoIfMissingThenContinues() {
        val cmd = PairingCommand.build("0".repeat(64))
        // (v3.2) الهاتف الجديد بلا مستودع: cd يفشل → git clone → cd ثانية → يكمل
        val firstCd = cmd.indexOf("cd ~/eiko/termux")
        val clone = cmd.indexOf("git clone https://github.com/ahmed1p7/phone-ai-agent.git ~/eiko")
        val secondCd = cmd.indexOf("cd ~/eiko/termux", clone + 1)
        val env = cmd.indexOf("echo \"EIKO_TOKEN=")
        assertTrue(firstCd >= 0)
        assertTrue(clone > firstCd)
        assertTrue(secondCd > clone)
        assertTrue(env > secondCd)
    }

    @Test fun envWriteHidesTheTokenInDotEnvFile() {
        val cmd = PairingCommand.build("deadbeef")
        assertTrue("الكتابة في .env بأسلوب الصدى الآمن", cmd.contains("echo \"EIKO_TOKEN=deadbeef\" > .env"))
    }

    @Test fun commandIsOneShellLineWithNoNewlines() {
        val cmd = PairingCommand.build("x".repeat(64))
        assertFalse(cmd.contains("\n"))
        assertFalse(cmd.contains("\r"))
    }

    @Test fun templateIsStableNoAccidentalRenames() {
        // حماية من التراجع: المسار القانوني ~/eiko والنسخ الاحتياطي والمفتاح ثابتة
        // كما توثق مواصفة الميزة (v3.2)
        assertTrue(PairingCommand.TEMPLATE.contains("cd ~/eiko/termux"))
        assertTrue(PairingCommand.TEMPLATE.contains(
            "git clone https://github.com/ahmed1p7/phone-ai-agent.git ~/eiko"))
        assertTrue(PairingCommand.TEMPLATE.contains("EIKO_TOKEN=%s"))
        assertEquals(1, PairingCommand.TEMPLATE.count { it == '%' })
    }
}
