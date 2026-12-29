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
import settle_detector
import dive_agent
import voice_loop
import voice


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
        # عزل الحلقة عن بطء settle الحقيقي (اختبارات الوحدة بلا انتظار)
        self._saved_sd = dive_agent.settle_detector
        self._saved_delay = dive_agent._fallback_delay_s
        dive_agent.settle_detector = None
        dive_agent._fallback_delay_s = lambda: 0.001

    def tearDown(self):
        dive_agent.settle_detector = self._saved_sd
        dive_agent._fallback_delay_s = self._saved_delay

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



class TestSettleDetector(unittest.TestCase):
    """Eiko-Dive القسم 4 — كاشف استقرار الشاشة (بصمة، لا sleep ثابت)"""

    def _cap(self, signatures):
        seq = list(signatures)
        def fn():
            if len(seq) > 1:
                return {"ok": True, "signature": seq.pop(0)}
            return {"ok": True, "signature": seq[0]}
        return fn

    def test_stable_immediately(self):
        info = settle_detector.wait_for_settle(
            from_signature="s1", stable_ms=20, timeout_ms=800, poll_ms=5,
            capture_fn=self._cap(["s1", "s1", "s1"]))
        self.assertTrue(info["settled"])
        self.assertFalse(info["timeout"])
        self.assertFalse(info["changed"])

    def test_changes_then_settles(self):
        info = settle_detector.wait_for_settle(
            from_signature="s1", stable_ms=20, timeout_ms=800, poll_ms=5,
            capture_fn=self._cap(["s2", "s2", "s2", "s2"]))
        self.assertTrue(info["settled"])
        self.assertTrue(info["changed"])
        self.assertEqual(info["signature"], "s2")

    def test_never_stable_times_out(self):
        counter = {"i": 0}
        def fn():
            counter["i"] += 1
            return {"ok": True, "signature": "s{}".format(counter["i"])}
        info = settle_detector.wait_for_settle(
            from_signature="s1", stable_ms=5000, timeout_ms=120, poll_ms=5,
            capture_fn=fn)
        self.assertFalse(info["settled"])
        self.assertTrue(info["timeout"])
        self.assertTrue(info["changed"])

    def test_config_defaults_are_sane(self):
        # القيم الافتراضية من config المرفق — حدود معقولة للهاتف
        self.assertLessEqual(settle_detector._cfg_get("settle_timeout_ms", 3000), 5000)
        self.assertLessEqual(settle_detector._cfg_get("settle_stable_ms", 300), 1000)
        self.assertGreaterEqual(settle_detector._cfg_get("settle_poll_ms", 250), 100)



class TestVoiceLoop(unittest.TestCase):
    """Eiko-Dive القسم 5 — حلقة الصوت: تنسيق الميكروفون والبارَج-إن"""

    def setUp(self):
        self.recorder = []
        self.mock = _patch_phone(PhoneMock())
        self._orig_run_command = voice_loop.run_command
        self._saved_stop = voice_loop.stop_speaking
        self._saved_loop = voice.listen_loop
        voice_loop.run_command = lambda text, **k: self.recorder.append(("run", text))
        voice_loop.stop_speaking = lambda: self.recorder.append(("stop_speaking",))

    def tearDown(self):
        voice_loop.run_command = self._orig_run_command
        voice_loop.stop_speaking = self._saved_stop
        voice.listen_loop = self._saved_loop

    def test_handle_runs_command(self):
        out = voice_loop._handle("افتح الكاميرا")
        self.assertEqual(self.recorder, [("run", "افتح الكاميرا")])
        self.assertIsNone(out)

    def test_handle_barge_word_stops_speaking(self):
        out = voice_loop._handle("اسكت")
        self.assertEqual(self.recorder, [("stop_speaking",)])
        self.assertIsNone(out)

    def test_handle_stop_word_ends_session(self):
        out = voice_loop._handle("توقف")
        self.assertFalse(out)
        self.assertEqual(self.recorder, [])

    def test_run_command_dive_and_speak(self):
        saved_task = dive_agent.run_task
        saved_speak = voice_loop.speak
        saved_notify = voice.notify
        saved_log = dive_agent.write_log
        try:
            dive_agent.run_task = lambda text, **k: {"success": True, "summary": "فتحت الكاميرا"}
            voice_loop.speak = lambda text, **k: self.recorder.append(("speak", text))
            voice.notify = lambda text: self.recorder.append(("notify", text))
            dive_agent.write_log = lambda t, r: None
            res = self._orig_run_command("افتح الكاميرا")
            self.assertTrue(res["success"])
            self.assertIn(("speak", "فتحت الكاميرا"), self.recorder)
            self.assertTrue(any(k == "notify" for k, _ in self.recorder))
        finally:
            dive_agent.run_task = saved_task
            voice_loop.speak = saved_speak
            voice.notify = saved_notify
            dive_agent.write_log = saved_log

    def test_voice_loop_pauses_and_resumes_app_mic(self):
        """تنسيق الميكروفون: التطبيق يستمع → pause قبل، resume بعدها (مشكلة السماع)"""
        st = phone.wake_status
        wc = phone.wake_control
        ll = voice.listen_loop
        self._saved_st, self._saved_wc = st, wc
        phone.wake_status = lambda: {"ok": True, "active": True}
        phone.wake_control = lambda action: self.recorder.append((action,)) or {"ok": True}
        voice.listen_loop = lambda **k: self.recorder.append(("listen",)) or 2
        try:
            executed = voice_loop.voice_loop(wake=True)
            self.assertEqual(executed, 2)
            self.assertIn(("pause",), self.recorder)
            self.assertIn(("listen",), self.recorder)
            self.assertIn(("resume",), self.recorder)
            # ترتيب التنسيق: pause قبل listen وresume بعده
            self.assertLess(self.recorder.index(("pause",)), self.recorder.index(("listen",)))
            self.assertLess(self.recorder.index(("listen",)), self.recorder.index(("resume",)))
        finally:
            phone.wake_status = self._saved_st
            phone.wake_control = self._saved_wc
            voice.listen_loop = ll


class TestEikoDiveDispatch(unittest.TestCase):
    """Eiko-Dive القسم 5 — توجيه أوامر التطبيق الواردة إلى القلب الغاطس"""

    def test_dive_enabled_from_config(self):
        import eiko
        self.assertTrue(eiko._dive_enabled())

    def test_dive_command_runs_dive_and_speaks(self):
        import eiko
        import daemon as daemon_mod
        import dive_agent
        rec = []
        saved = (dive_agent.run_task, daemon_mod.battery_pct,
                 daemon_mod.voice_paused, voice.speak, voice.notify)
        try:
            dive_agent.run_task = lambda text, **k: rec.append(("dive", text)) or {
                "success": True, "summary": "تم فتح الكاميرا"}
            daemon_mod.battery_pct = lambda: 100
            daemon_mod.voice_paused = lambda pct, threshold=15: False
            voice.speak = lambda text: rec.append(("speak", text))
            voice.notify = lambda text: rec.append(("notify", text))
            out = eiko._dive_command("افتح الكاميرا")
            self.assertEqual(out, "تم فتح الكاميرا")
            self.assertEqual(rec[0], ("dive", "افتح الكاميرا"))
            self.assertIn(("speak", "تم فتح الكاميرا"), rec)
        finally:
            (dive_agent.run_task, daemon_mod.battery_pct,
             daemon_mod.voice_paused, voice.speak, voice.notify) = saved


def _main():
    loader = unittest.TestLoader()
    suite = unittest.TestSuite([
        loader.loadTestsFromTestCase(TestScreenReader),
        loader.loadTestsFromTestCase(TestActionExecutor),
        loader.loadTestsFromTestCase(TestLocalModel),
        loader.loadTestsFromTestCase(TestDiveAgentLoop),
        loader.loadTestsFromTestCase(TestModelLaunchFlags),
        loader.loadTestsFromTestCase(TestSettleDetector),
        loader.loadTestsFromTestCase(TestVoiceLoop),
        loader.loadTestsFromTestCase(TestEikoDiveDispatch),
    ])
    runner = unittest.TextTestRunner(verbosity=1)
    ok = runner.run(suite).wasSuccessful()
    print("=" * 48)
    print("Eiko-Dive: كل الاختبارات ناجحة" if ok else "فشلت اختبارات Eiko-Dive")
    print("=" * 48)
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    _main()
