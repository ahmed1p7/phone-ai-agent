# -*- coding: utf-8 -*-
"""
اختبارات Eiko-Dive (الأقسام 2) — بلا هاتف وبلا إنترنت وبلا نموذج:
screen_reader (SoM + بصمة + احتياط التوافق)، action_executor (حل الأهداف
والمرادفات)، local_model (تحليل قرار JSON)، dive_agent (الحلقة وكاسرها).

التشغيل (داخل مجلد termux):
    python test_dive.py
"""
import json
import os
import sys
import tempfile
import unittest

# مجلد بيانات مؤقت للاختبارات — لا نلمس /sdcard ولا بيانات حقيقية
TEST_DATA = tempfile.mkdtemp(prefix="eiko_dive_test_")
os.environ["EIKO_DATA_DIR"] = TEST_DATA
os.environ["EIKO_SECRETS_FILE"] = os.path.join(TEST_DATA, "secrets.json")

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import phone
import action_executor
import local_model
import local_models
import screen_reader
import dive_agent


# ================= أدوات المحاكاة =================

def _old_screen(texts):
    """شاشة بصيغة تطبيق قديم (بلا som/signature/keyboard) — يختبر احتياط التوافق"""
    ui_tree = []
    nodes = []
    nid = 0
    for text, clickable, editable, scrollable in texts:
        nid += 1
        entry = {"id": nid, "text": text, "c": [nid * 40, 200], "res": "view{}".format(nid)}
        if clickable:
            entry["clickable"] = True
        if editable:
            entry["editable"] = True
        if scrollable:
            entry["scrollable"] = True
        ui_tree.append(entry)
        node = dict(entry)
        node["cls"] = "android.widget.Button" if clickable else "android.widget.TextView"
        node["b"] = [0, 0, 100, 100]
        node["enabled"] = True
        nodes.append(node)
    return {"ok": True, "app": "com.example.app", "active_package": "com.example.app",
            "app_label": "تطبيق الاختبار", "activity": "Main",
            "size": [1080, 2400], "count": len(nodes),
            "ui_tree": ui_tree, "nodes": nodes}


def _mark(n, node_id, label="زر", role="button", x=50, y=200, flags=None):
    return {"n": n, "id": node_id, "role": role, "label": label, "value": "",
            "x": x, "y": y, "flags": flags or []}


class PhoneMock(object):
    """محاكاة phone: يسجل نداءات do ويرجع شاشة/تطبيقات قابلة للضبط"""

    def __init__(self, screens=None):
        self.screens = list(screens or [])
        self.calls = []
        self.apps_reply = {"ok": True, "apps": [
            {"app": "الكاميرا", "package": "com.sec.android.app.camera"}]}

    def screen(self):
        return self.screens[0] if self.screens else _old_screen([])

    def do(self, action, args=None):
        self.calls.append((action, args or {}))
        return {"ok": True, "detail": "نفذ {}".format(action)}

    def wait_app(self, timeout_seconds=8):
        return True

    def apps(self):
        return self.apps_reply


def _patch_phone(mock, screens=None):
    if screens is not None:
        mock.screens = list(screens)
    mock.calls = []
    phone.screen = mock.screen
    phone.do = mock.do
    phone.wait_app = mock.wait_app
    phone.apps = mock.apps
    return mock


class TestScreenReader(unittest.TestCase):

    def test_fallback_builds_marks_from_old_app(self):
        """تطبيق قديم بلا som → تُبنى العلامات من ui_tree بالترقيم 1..N"""
        scr = _old_screen([
            ("عنوان", False, False, False),
            ("إرسال", True, False, False),
            ("بحث", False, True, False),
            ("قائمة", False, False, True),
            ("نص عادي", False, False, False),
        ])
        _patch_phone(PhoneMock([scr]))
        out = screen_reader.capture()
        self.assertTrue(out["ok"])
        # العنوان والنص العادي غير قابلين للتفاعل → لا يُرقَّمان
        self.assertEqual(len(out["marks"]), 3)
        self.assertEqual([m["n"] for m in out["marks"]], [1, 2, 3])
        roles = [m["role"] for m in out["marks"]]
        self.assertEqual(roles, ["button", "field", "list"])
        # البصمة موجودة (احتياط) ولوحة المفاتيح غيرeline مفتوحة
        self.assertTrue(out["signature"])
        self.assertFalse(out["keyboard"])

    def test_render_line_format(self):
        line = screen_reader.render_line(_mark(3, 7, label="إرسال", x=540, y=1200,
                                               flags=["disabled"]))
        self.assertEqual(line, '#3 button "إرسال" (540, 1200) [disabled]')

    def test_new_app_som_passthrough(self):
        """تطبيق Eiko-Dive يرسل som/signature/keyboard → تُستخدم كما هي"""
        scr = _old_screen([])
        scr["som"] = [_mark(1, 9, label="زر", role="button"),
                      _mark(2, 10, label="حقل", role="field")]
        scr["signature"] = "abc123"
        scr["keyboard"] = True
        _patch_phone(PhoneMock([scr]))
        out = screen_reader.capture()
        self.assertEqual(len(out["marks"]), 2)
        self.assertEqual(out["signature"], "abc123")
        self.assertTrue(out["keyboard"])
        self.assertEqual(out["som_lines"][0], '#1 button "زر" (50, 200)')

    def test_signature_changes_with_content(self):
        scr1 = _old_screen([("تفاحات", True, False, False)])
        scr2 = _old_screen([("تفاحات", True, False, False)])
        scr3 = _old_screen([("موز", True, False, False)])
        sig1 = screen_reader._signature_fallback(scr1, screen_reader._marks_from_tree(scr1))
        sig2 = screen_reader._signature_fallback(scr2, screen_reader._marks_from_tree(scr2))
        sig3 = screen_reader._signature_fallback(scr3, screen_reader._marks_from_tree(scr3))
        self.assertEqual(sig1, sig2)
        self.assertNotEqual(sig1, sig3)

    def test_find_mark_and_mark_by_text(self):
        marks = [_mark(1, 5, label="إرسال"), _mark(2, 6, label="الرجوع")]
        self.assertEqual(screen_reader.find_mark(marks, 2)["id"], 6)
        self.assertIsNone(screen_reader.find_mark(marks, 99))
        # مطابقة عربية مبسطة (بلا تطبيع قد تفشل بسبب الهمزات)
        m = screen_reader.mark_by_text(marks, "ارسال")
        self.assertIsNotNone(m)

    def test_budget_caps_and_renumbers(self):
        scr = _old_screen([("زر{}".format(i), True, False, False) for i in range(60)])
        _patch_phone(PhoneMock([scr]))
        out = screen_reader.capture()
        self.assertLessEqual(len(out["marks"]), screen_reader.DEFAULT_SOM_BUDGET)
        self.assertEqual([m["n"] for m in out["marks"]],
                         list(range(1, len(out["marks"]) + 1)))


class TestActionExecutor(unittest.TestCase):

    def setUp(self):
        self.mock = _patch_phone(PhoneMock())

    def _screen(self):
        return {"ok": True, "app": "com.example.app", "signature": "s1",
                "marks": [_mark(1, 11, label="إرسال", x=540, y=1200),
                          _mark(2, 12, label="بحث", role="field", x=100, y=300)]}

    def test_tap_by_mark_resolves_to_click_node(self):
        res = action_executor.execute({"action": "tap", "args": {"mark": 1}}, self._screen())
        self.assertTrue(res["ok"])
        self.assertEqual(self.mock.calls[-1], ("click_node", {"node": 11}))

    def test_tap_by_coordinates(self):
        res = action_executor.execute(
            {"action": "tap", "args": {"x": 700, "y": 900}}, self._screen())
        self.assertTrue(res["ok"])
        self.assertEqual(self.mock.calls[-1], ("tap", {"x": 700, "y": 900}))

    def test_tap_by_label(self):
        res = action_executor.execute(
            {"action": "tap", "args": {"label": "إرسال"}}, self._screen())
        self.assertTrue(res["ok"])
        self.assertEqual(self.mock.calls[-1], ("click_node", {"node": 11}))

    def test_type_with_mark_taps_field_first(self):
        res = action_executor.execute(
            {"action": "type", "args": {"mark": 2, "text": "مرحبا"}}, self._screen())
        self.assertTrue(res["ok"])
        verbs = [c[0] for c in self.mock.calls]
        self.assertEqual(verbs, ["click_node", "type"])
        self.assertEqual(self.mock.calls[-1][1], {"text": "مرحبا"})

    def test_type_without_text_fails(self):
        res = action_executor.execute({"action": "type", "args": {}}, self._screen())
        self.assertFalse(res["ok"])

    def test_scroll_and_bad_direction(self):
        res = action_executor.execute(
            {"action": "scroll", "args": {"direction": "down"}}, self._screen())
        self.assertTrue(res["ok"])
        self.assertEqual(self.mock.calls[-1], ("scroll", {"direction": "down"}))
        res = action_executor.execute(
            {"action": "scroll", "args": {"direction": "diagonal"}}, self._screen())
        self.assertFalse(res["ok"])

    def test_open_app_passes_name(self):
        res = action_executor.execute(
            {"action": "open_app", "args": {"app": "الكاميرا"}}, self._screen())
        self.assertTrue(res["ok"])
        self.assertEqual(self.mock.calls[-1], ("open_app", {"app": "الكاميرا"}))

    def test_global_actions(self):
        for verb in ("back", "home", "recents"):
            res = action_executor.execute({"action": verb, "args": {}}, self._screen())
            self.assertTrue(res["ok"])
            self.assertEqual(self.mock.calls[-1][0], verb)

    def test_synonyms_normalized(self):
        res = action_executor.execute(
            {"action": "click", "args": {"mark": 1}}, self._screen())
        self.assertTrue(res["ok"])
        self.assertEqual(self.mock.calls[-1], ("click_node", {"node": 11}))
        res = action_executor.execute(
            {"action": "press", "args": {"x": 5, "y": 6}}, self._screen())
        self.assertEqual(self.mock.calls[-1], ("tap", {"x": 5, "y": 6}))

    def test_done_returns_summary(self):
        res = action_executor.execute(
            {"action": "done", "args": {"summary": "تم فتح الكاميرا"}}, self._screen())
        self.assertTrue(res["ok"])
        self.assertTrue(res["done"])
        self.assertEqual(res["summary"], "تم فتح الكاميرا")
        # مرادف finish → done
        res2 = action_executor.execute({"action": "finish", "args": {}}, self._screen())
        self.assertTrue(res2.get("done"))

    def test_unknown_action_rejected(self):
        res = action_executor.execute({"action": "dance", "args": {}}, self._screen())
        self.assertFalse(res["ok"])

    def test_swipe_direction_maps_to_scroll(self):
        res = action_executor.execute(
            {"action": "swipe", "args": {"direction": "up"}}, self._screen())
        self.assertTrue(res["ok"])
        self.assertEqual(self.mock.calls[-1][0], "scroll")

    def test_wait_sleeps_capped(self):
        res = action_executor.execute(
            {"action": "wait", "args": {"seconds": 99}}, self._screen())
        self.assertTrue(res["ok"])


class TestLocalModel(unittest.TestCase):

    def test_parse_clean_json(self):
        d = local_model.parse_decision('{"action": "tap", "args": {"mark": 3}, "reason": "لأن"}')
        self.assertEqual(d["action"], "tap")
        self.assertEqual(d["args"], {"mark": 3})
        self.assertEqual(d["reason"], "لأن")

    def test_parse_json_in_prose(self):
        text = 'سأفعل التالي: {"action": "scroll", "args": {"direction": "down"}, "reason": "لإظهار المزيد"} هذه خطوتي.'
        d = local_model.parse_decision(text)
        self.assertEqual(d["action"], "scroll")

    def test_parse_defaults(self):
        d = local_model.parse_decision('{"action": "back"}')
        self.assertEqual(d["args"], {})
        self.assertEqual(d["reason"], "")

    def test_parse_missing_json_raises(self):
        self.assertRaises(ValueError, local_model.parse_decision, "لا يوجد JSON هنا")

    def test_parse_missing_action_raises(self):
        self.assertRaises(ValueError, local_model.parse_decision, '{"args": {}}')

    def test_user_prompt_contains_som_and_stuck(self):
        screen = {"ok": True, "app_label": "الإعدادات", "keyboard": True,
                  "som_lines": ['#1 button "الوضع الداكن" (540, 900)'],
                  "marks": [], "signature": "x"}
        p = local_model.build_user_prompt("فعّل الوضع الداكن", screen,
                                           history_lines=["tap #1 → نجح"], stuck=1)
        self.assertIn("الإعدادات", p)
        self.assertIn("#1 button", p)
        self.assertIn("فعّل الوضع الداكن", p)
        self.assertIn("tap #1 → نجح", p)
        self.assertIn("لم تتغير", p)
        self.assertIn("لوحة المفاتيح", p)


class TestDiveAgentLoop(unittest.TestCase):

    def setUp(self):
        self.mock = _patch_phone(PhoneMock())

    def _screen(self, signature):
        scr = _old_screen([("زر", True, False, False)])
        scr["signature"] = signature
        scr["som"] = [_mark(1, 11, label="زر")]
        return scr

    def test_success_open_then_done(self):
        screens = [self._screen("s1"), self._screen("s2"), self._screen("s3"),
                   self._screen("s4")]
        decisions = [
            {"action": "open_app", "args": {"app": "الكاميرا"}, "reason": "فتح"},
            {"action": "done", "args": {"summary": "فتحت الكاميرا"}, "reason": "اكتمل"},
        ]
        it = iter(decisions)
        think = lambda task, scr, hist, stuck, notes: next(it)
        capture = lambda: (screens.pop(0) if screens else self._screen("s9"))
        result = dive_agent.run_task("افتح الكاميرا", max_steps=6,
                                     think_fn=think, capture_fn=capture)
        self.assertTrue(result["success"])
        self.assertEqual(result["steps"], 2)
        self.assertEqual(result["summary"], "فتحت الكاميرا")

    def test_loop_breaker_stops_repetition(self):
        scr = self._screen("same")
        capture = lambda: scr
        same_tap = {"action": "tap", "args": {"mark": 1}, "reason": "محاولة"}
        think = lambda *a, **k: dict(same_tap)
        result = dive_agent.run_task("اضغط الزر", max_steps=10,
                                      think_fn=think, capture_fn=capture)
        self.assertFalse(result["success"])
        self.assertIn("حلقة", result["summary"])

    def test_max_steps_reached(self):
        screens = [self._screen("s{}".format(i)) for i in range(30)]
        capture = lambda: (screens.pop(0) if screens else self._screen("s-end"))
        scroll = {"action": "scroll", "args": {"direction": "down"}, "reason": "بحث"}
        think = lambda *a, **k: dict(scroll)
        result = dive_agent.run_task("ابحث", max_steps=3,
                                     think_fn=think, capture_fn=capture)
        self.assertFalse(result["success"])
        self.assertEqual(result["steps"], 3)
        self.assertIn("سقف", result["summary"])

    def test_unreadable_screen_fails_gracefully(self):
        capture = lambda: {"ok": False, "error": "لا شاشة"}
        result = dive_agent.run_task("أي شيء", max_steps=3,
                                     think_fn=lambda *a, **k: {}, capture_fn=capture)
        self.assertFalse(result["success"])
        self.assertIn("قراءة الشاشة", result["summary"])

    def test_empty_task(self):
        result = dive_agent.run_task("")
        self.assertFalse(result["success"])



class TestModelLaunchFlags(unittest.TestCase):
    """Eiko-Dive القسم 3 — أعلام الاستدلال من config inference"""

    def test_full_flags(self):
        cfg = {"inference": {"n_gpu_layers": -1, "no_mmap": True,
                             "n_parallel": 1, "n_threads": 4}}
        self.assertEqual(local_models._llama_extra_flags(cfg),
                         ["-ngl", "-1", "--no-mmap", "-np", "1", "-t", "4"])

    def test_empty_and_missing(self):
        self.assertEqual(local_models._llama_extra_flags({}), [])
        self.assertEqual(local_models._llama_extra_flags({"inference": {}}), [])
        self.assertEqual(local_models._llama_extra_flags({"inference": "bad"}), [])
        self.assertEqual(local_models._llama_extra_flags(
            {"inference": {"no_mmap": False}}), [])

    def test_gpu_only(self):
        self.assertEqual(local_models._llama_extra_flags(
            {"inference": {"n_gpu_layers": 20}}), ["-ngl", "20"])

    def test_dive_section_in_shipped_config(self):
        """config.json المرفق يحوي قسم dive مع القيم الموثقة"""
        import json as _json
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)),
                               "config.json"), encoding="utf-8") as f:
            cfg = _json.load(f)
        d = cfg.get("dive") or {}
        self.assertEqual(d.get("max_steps"), 30)
        self.assertGreaterEqual(d.get("som_budget"), 20)
        inf = cfg.get("inference") or {}
        self.assertEqual(inf.get("n_gpu_layers"), -1)


def _main():
    loader = unittest.TestLoader()
    suite = unittest.TestSuite([
        loader.loadTestsFromTestCase(TestScreenReader),
        loader.loadTestsFromTestCase(TestActionExecutor),
        loader.loadTestsFromTestCase(TestLocalModel),
        loader.loadTestsFromTestCase(TestDiveAgentLoop),
        loader.loadTestsFromTestCase(TestModelLaunchFlags),
    ])
    runner = unittest.TextTestRunner(verbosity=1)
    ok = runner.run(suite).wasSuccessful()
    print("=" * 48)
    print("Eiko-Dive: كل اختبارات القسم 2 ناجحة" if ok else "فشلت اختبارات Eiko-Dive")
    print("=" * 48)
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    _main()
