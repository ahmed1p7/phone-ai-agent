# -*- coding: utf-8 -*-
"""
test_bin_heal — اختبارات شفاء صلاحية التنفيذ لأمر «eiko» (v3.2).

السبب الجذري المكتشف على هاتف حقيقي:
    bin/eiko وصل عبر git بوضع 100644 (بلا +x) فأنتج «Permission denied»
    مباشرة بعد إضافته إلى PATH — رغم أن كل شيء آخر سليم.

الشفاء المزدوج الذي تغطيه هذه الاختبارات (يعمل مهما كان وضع git):
    1) غلاف bin/eiko نفسه: أول تشغيل عبر bash يعيد +x للملف، فيعمل
       «eiko start» مباشرة في كل مرة بعدها.
    2) التثبيت (python eiko.py install — أو sh داخل الغلاف نفسه عند
       نسخ eiko.py قديمة بلا أمر install): يعيد +x للغلاف ويصل وصلة
       $PREFIX/bin/eiko — شفاء كامل مهما كان إصدار eiko.py.

تعمل بلا هاتف وبلا شبكة — مثل بقية اختبارات termux.
"""
import os
import shutil
import subprocess
import tempfile
import unittest

import procman

HERE = os.path.dirname(os.path.abspath(__file__))
WRAPPER = os.path.join(HERE, "bin", "eiko")


class BinEikoSelfHealTests(unittest.TestCase):
    """الشفاء الأول: الغلاف يعيد +x لنفسه عند أول تشغيل عبر bash."""

    def test_wrapper_self_heals_lost_exec_bit(self):
        os.chmod(WRAPPER, 0o644)          # كما وصل من git بلا +x
        try:
            r = subprocess.run(["bash", WRAPPER, "install"], capture_output=True,
                               text=True, timeout=120, cwd=HERE)
            self.assertEqual(r.returncode, 0, r.stderr)
            self.assertTrue(os.access(WRAPPER, os.X_OK),
                            "الغلاف لم يعد صلاحية +x لنفسه")
        finally:
            os.chmod(WRAPPER, 0o755)

    def test_install_bootstraps_in_pure_sh_for_old_eiko_py(self):
        # هاتف بمستودع عند نسخة v3 من eiko.py (بلا أمر install): التثبيت
        # يعمل من الغلاف نفسه في sh خالص — +x للغلاف + وصلة $PREFIX/bin
        tmp = tempfile.mkdtemp(prefix="eiko_sh_")
        try:
            repo = os.path.join(tmp, "termux")
            os.makedirs(os.path.join(repo, "bin"))
            wrap = os.path.join(repo, "bin", "eiko")
            shutil.copyfile(WRAPPER, wrap)
            os.chmod(wrap, 0o644)          # كما يصل من git بلا +x
            with open(os.path.join(repo, "eiko.py"), "w", encoding="utf-8") as f:
                f.write("# eiko.py stub (v3): does not define the install command\n")
            prefix = os.path.join(tmp, "usr")
            os.makedirs(os.path.join(prefix, "bin"))
            env = dict(os.environ)
            env["PREFIX"] = prefix
            env.pop("TERMUX_PREFIX", None)
            env.pop("TERMUX_VERSION", None)
            r = subprocess.run(["bash", wrap, "install"], capture_output=True,
                               text=True, timeout=60, env=env, cwd=tmp)
            self.assertEqual(r.returncode, 0, r.stderr)
            self.assertTrue(os.access(wrap, os.X_OK),
                            "الغلاف (sh) لم يعد صلاحية +x لنفسه")
            self.assertTrue(os.path.islink(os.path.join(prefix, "bin", "eiko")),
                            "لم تُنشأ وصلة $PREFIX/bin/eiko")
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def test_wrapper_source_contains_self_heal(self):
        with open(WRAPPER, "r", encoding="utf-8") as f:
            body = f.read()
        self.assertIn("chmod +x", body)            # آلية الشفاء نفسها
        self.assertIn("cmd_install", body)         # بوابة التوافق مع eiko.py القديم
        self.assertIn("readlink", body)             # حل الوصلة الرمزية
        self.assertIn("eiko.py", body)              # التمرير إلى العقل


class InstallHealTests(unittest.TestCase):
    """الشفاء الثاني: python eiko.py install يعيد +x ويثبت وصلة $PREFIX/bin."""

    def setUp(self):
        self._env = dict(os.environ)
        self.tmp = tempfile.mkdtemp(prefix="eiko_heal_")
        os.environ["TERMUX_PREFIX"] = os.path.join(self.tmp, "usr")
        os.environ.pop("TERMUX_VERSION", None)

    def tearDown(self):
        os.environ.clear()
        os.environ.update(self._env)
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_install_restores_exec_bit_and_links(self):
        os.chmod(WRAPPER, 0o644)          # محاكاة الوصول بلا +x
        try:
            dst = procman.install_command()
            self.assertTrue(dst)
            self.assertTrue(os.access(WRAPPER, os.X_OK),
                            "install_command لم يعد صلاحية +x لغلاف bin/eiko")
            self.assertTrue(os.path.islink(dst), dst)
            self.assertEqual(os.path.realpath(dst), os.path.realpath(WRAPPER))
        finally:
            os.chmod(WRAPPER, 0o755)


if __name__ == "__main__":
    unittest.main()
