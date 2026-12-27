# -*- coding: utf-8 -*-
"""
اختبارات procman/miclock/local_models v3 — تغطي حالات:
- تعارض المنافذ (منفذ محجوز → اختيار منفذ حر وتحديث config)
- إيقاف الديمون الموثوق (TERM → KILL مع تحقق نهائي، بلا ps/pkill)
- تعارض الميكروفون (مالك واحد: التطبيق أم الوكيل، إيقاف/استئناف تلقائي)
- كتم ضجيج نموذج الرؤية عند تعطيله (لا مسار في الرسالة)
- إعادة المحاولة عند 503/400 من llama-server برسالة عربية

تعمل بلا هاتف وبلا شبكة خارجية — كل شيء محلي (خيوط HTTP مؤقتة للفحص).
"""
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import procman
import miclock
import phone
import security

import local_models


def _free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


class _JsonHandler(BaseHTTPRequestHandler):
    payloads = {}

    def do_GET(self):
        body = json.dumps(self.payloads.get("GET:" + self.path, {"ok": True})).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        self.rfile.read(n)
        status, body = self.payloads.get("POST:" + self.path, (200, b'{"ok":true}'))
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        pass


def _serve(payloads):
    srv = ThreadingHTTPServer(("127.0.0.1", 0), _JsonHandler)
    _JsonHandler.payloads = payloads
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    return srv


# ================= المنافذ =================

class TestPorts(unittest.TestCase):

    def test_port_free_then_busy(self):
        p = _free_port()
        self.assertTrue(procman.port_free(p))
        s = socket.socket()
        s.bind(("127.0.0.1", p))
        s.listen(1)
        self.assertFalse(procman.port_free(p))
        self.assertTrue(procman.port_busy(p))
        s.close()

    def test_pick_free_port_skips_busy_and_reserved(self):
        busy = _free_port()
        s = socket.socket()
        s.bind(("127.0.0.1", busy))
        s.listen(1)
        try:
            # المفضل محجوز فعلاً → يجب أن يعيد غيره (ولا 8080/8090 أبداً)
            picked = procman.pick_free_port(busy, avoid=(9999,))
            self.assertIsNotNone(picked)
            self.assertNotEqual(picked, busy)
            self.assertNotIn(picked, procman.RESERVED_PORTS)
            self.assertNotEqual(picked, 9999)
            self.assertTrue(procman.port_free(picked))
        finally:
            s.close()

    def test_pick_free_port_prefers_free_preferred(self):
        p = _free_port()
        self.assertEqual(procman.pick_free_port(p), p)


# ================= العمليات (بلا ps/pkill — /proc مباشرة) =================

class TestProcesses(unittest.TestCase):

    def test_pid_alive_and_cmdline(self):
        self.assertFalse(procman.pid_alive(999999))
        self.assertTrue(procman.pid_alive(os.getpid()))
        self.assertIn("python", procman.read_cmdline(os.getpid()).lower())

    def test_pids_matching_finds_marker(self):
        marker = "eiko-test-marker-98321"
        proc = subprocess.Popen(
            [sys.executable, "-c",
             "import sys, time; sys.argv=[%r]; [time.sleep(1)]" % marker],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            deadline = time.time() + 5
            found = []
            while time.time() < deadline:
                found = procman.pids_matching(marker)
                if found:
                    break
                time.sleep(0.1)
            self.assertIn(proc.pid, found)
        finally:
            proc.kill()
            proc.wait()

    def test_stop_pid_kills_stubborn_process(self):
        # عملية تتجاهل SIGTERM (معالج يدور) → التصعيد إلى SIGKيل إلزامي
        code = ("import signal, time; signal.signal(signal.SIGTERM, "
                "signal.SIG_IGN); [time.sleep(0.5) for _ in range(600)]")
        proc = subprocess.Popen([sys.executable, "-c", code],
                                stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL)
        deadline = time.time() + 5
        while time.time() < deadline and not procman.pid_alive(proc.pid):
            time.sleep(0.05)
        self.assertTrue(procman.pid_alive(proc.pid))
        self.assertTrue(procman.stop_pid(proc.pid, grace=1.0))
        self.assertFalse(procman.pid_alive(proc.pid))

    def test_stop_stale_eiko_pattern(self):
        # نسخة وكيل عالقة بأمان تام: ملف eiko.py وهمي في مجلد مؤقت ينام فقط —
        # cmdline يطابق النمط "eiko.py --daemon" الذي يقتله procman.stop_stale_eiko
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            fake_eiko = os.path.join(d, "eiko.py")
            with open(fake_eiko, "w", encoding="utf-8") as f:
                f.write("import time\n[time.sleep(1) for _ in range(600)]\n")
            proc = subprocess.Popen(
                [sys.executable, fake_eiko, "--daemon"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            deadline = time.time() + 5
            seen = False
            while time.time() < deadline:
                if proc.pid in procman.pids_matching("eiko.py --daemon"):
                    seen = True
                    break
                time.sleep(0.05)
            self.assertTrue(seen, "لم يُرصد النمط eiko.py --daemon في /proc")
            stopped = procman.stop_matching("eiko.py --daemon", grace=2.0)
            self.assertIn(proc.pid, stopped)
            self.assertFalse(procman.pid_alive(proc.pid))


# ================= HTTP / جاهزية =================

class TestHealth(unittest.TestCase):

    def test_wait_http_ok_success(self):
        srv = _serve({"GET:/health": {"ok": True, "api": "x"}})
        try:
            ok, snap = procman.wait_http_ok(
                "http://127.0.0.1:%d/health" % srv.server_address[1],
                timeout_s=3)
            self.assertTrue(ok)
            self.assertEqual(snap.get("api"), "x")
        finally:
            srv.shutdown()

    def test_wait_http_ok_timeout(self):
        ok, err = procman.wait_http_ok("http://127.0.0.1:1/health", timeout_s=1,
                                        interval=0.2)
        self.assertFalse(ok)
        self.assertTrue(err)


# ================= config.json =================

class TestConfigUpdate(unittest.TestCase):

    def test_update_config_roundtrip(self):
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "config.json")
            with open(path, "w", encoding="utf-8") as f:
                json.dump({"daemon_port": 8090, "keep_alive_service": True}, f)
            out = procman.update_config(path, {"daemon_port": 8095})
            self.assertEqual(out["daemon_port"], 8095)
            self.assertTrue(out["keep_alive_service"])  # بقية المفاتيح محفوظة
            self.assertEqual(procman.load_config(path)["daemon_port"], 8095)

    def test_update_config_missing_file(self):
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "config.json")
            out = procman.update_config(path, {"x": 1})
            self.assertEqual(out["x"], 1)


# ================= miclock — مالك الميكروفون الوحيد =================

class TestMicLock(unittest.TestCase):

    def setUp(self):
        self._old_status = phone.wake_status
        self._old_control = phone.wake_control
        self.calls = []
        miclock.touch_session_flag(False)
        self.state = {"running": False, "continuous": False}

        def fake_status():
            return {"ok": True, "running": self.state["running"],
                    "continuous": self.state["continuous"]}

        phone.wake_status = fake_status

    def tearDown(self):
        phone.wake_status = self._old_status
        phone.wake_control = self._old_control
        miclock.touch_session_flag(False)

    def test_owner_none_when_idle(self):
        self.assertIsNone(miclock.owner())
        self.assertFalse(miclock.app_owns_mic())

    def test_owner_app_when_continuous(self):
        self.state.update(running=True, continuous=True)
        self.assertEqual(miclock.owner(), "app")
        self.assertTrue(miclock.app_owns_mic())

    def test_owner_termux_overrides_app(self):
        self.state.update(running=True, continuous=True)
        miclock.touch_session_flag(True)
        self.assertEqual(miclock.owner(), "termux")  # جلسة Termux مقدمة
        miclock.touch_session_flag(False)
        self.assertEqual(miclock.owner(), "app")

    def test_session_pauses_and_resumes_app(self):
        self.state.update(running=True, continuous=True)

        def fake_control(action):
            self.calls.append(action)
            return {"ok": True}

        phone.wake_control = fake_control
        with miclock.termux_voice_session():
            self.assertEqual(self.calls, ["pause"])
        self.assertEqual(self.calls, ["pause", "resume"])

    def test_session_skips_pause_when_app_idle(self):
        def fake_control(action):
            self.calls.append(action)
            return {"ok": False}

        phone.wake_control = fake_control
        with miclock.termux_voice_session():
            pass
        self.assertEqual(self.calls, [])  # التطبيق لا يستمع → لا طلب إيقاف

    def test_session_resumes_even_on_error_inside(self):
        self.state.update(running=True, continuous=True)
        phone.wake_control = lambda a: {"ok": True}
        with self.assertRaises(RuntimeError):
            with miclock.termux_voice_session():
                miclock.touch_session_flag(True)
                raise RuntimeError("boom")
        self.assertFalse(miclock.termux_session_active())


# ================= local_models — البوابة والمنافذ =================

class TestLocalModels(unittest.TestCase):

    def test_vision_disabled_reason_has_no_path(self):
        # v3: المعطلة (الافتراضي) لا تذكر مسار نموذج أبداً — كتم الضجيج
        old = security.CONFIG.get("local_vision_enabled")
        security.CONFIG["local_vision_enabled"] = False
        try:
            ok, why = local_models.available("vision")
            self.assertFalse(ok)
            self.assertIn("معطلة", why)
            self.assertNotIn("/sdcard", why)
            self.assertNotIn(".gguf", why)
        finally:
            if old is None:
                security.CONFIG.pop("local_vision_enabled", None)
            else:
                security.CONFIG["local_vision_enabled"] = old

    def test_pick_port_updates_config_via_update_config(self):
        busy = _free_port()
        s = socket.socket()
        s.bind(("127.0.0.1", busy))
        s.listen(1)
        recorded = {}
        old_upd = procman.update_config
        old_cfg = dict(security.CONFIG)

        def fake_update(path, updates):
            recorded.update(updates)
            security.CONFIG.update(updates)
            return dict(security.CONFIG)

        procman.update_config = fake_update
        security.CONFIG["llama_port_text"] = busy
        security.CONFIG["llama_port_vision"] = 8082
        try:
            picked = local_models._pick_port_for("text")
            self.assertIsNotNone(picked)
            self.assertNotEqual(picked, busy)
            self.assertNotIn(picked, procman.RESERVED_PORTS)
            self.assertEqual(recorded.get("llama_port_text"), picked)
        finally:
            procman.update_config = old_upd
            security.CONFIG.clear()
            security.CONFIG.update(old_cfg)
            s.close()

    def test_chat_retries_503_then_succeeds(self):
        # llama-server يرد 503 (تحميل النموذج) ثم 200 — يجب أن ينجح بالمحاولة
        counter = {"n": 0}

        class H(BaseHTTPRequestHandler):
            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                self.rfile.read(n)
                counter["n"] += 1
                if counter["n"] < 2:
                    body = b'{"error":"loading"}'
                    self.send_response(503)
                else:
                    body = json.dumps({"choices": [
                        {"message": {"content": '{"action":"done","args":{},"reason":"ok"}'}}]}).encode()
                    self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, fmt, *args):
                pass

        srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        try:
            out = local_models._chat(srv.server_address[1], "sys", "user",
                                     retries=3)
            self.assertIn("done", out)
            self.assertGreaterEqual(counter["n"], 2)
        finally:
            srv.shutdown()

    def test_chat_final_error_is_arabic_with_hint(self):
        class H(BaseHTTPRequestHandler):
            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                self.rfile.read(n)
                body = b'{"error":"nope"}'
                self.send_response(503)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, fmt, *args):
                pass

        srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        try:
            with self.assertRaises(RuntimeError) as ctx:
                local_models._chat(srv.server_address[1], "s", "u", retries=2)
            msg = str(ctx.exception)
            self.assertIn("نموذج المحلي", msg)
            self.assertIn("doctor --fix", msg)
        finally:
            srv.shutdown()


class InstallCommandTests(unittest.TestCase):
    """eiko install — وصلة رمزية في $PREFIX/bin تعمل من أي مكان."""

    def setUp(self):
        self._env = dict(os.environ)
        self.tmp = tempfile.mkdtemp(prefix="eiko_install_")
        os.environ["TERMUX_PREFIX"] = os.path.join(self.tmp, "usr")
        os.environ.pop("TERMUX_VERSION", None)

    def tearDown(self):
        os.environ.clear()
        os.environ.update(self._env)
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_symlink_created_and_idempotent(self):
        dst = procman.install_command()
        self.assertTrue(dst)
        self.assertTrue(os.path.islink(dst), dst)
        self.assertEqual(os.path.realpath(dst),
                         os.path.realpath(os.path.join(HERE, "bin", "eiko")))
        # استدعاء ثانٍ يحدّث الوصلة نفسها (idempotent) لا يكررها أو يفسدها
        dst2 = procman.install_command()
        self.assertEqual(dst, dst2)
        self.assertTrue(os.path.islink(dst2))
        self.assertEqual(os.path.realpath(dst2),
                         os.path.realpath(os.path.join(HERE, "bin", "eiko")))

    def test_existing_real_executable_is_left_alone(self):
        bindir = os.path.join(self.tmp, "usr", "bin")
        os.makedirs(bindir, exist_ok=True)
        real = os.path.join(bindir, "eiko")
        with open(real, "w", encoding="utf-8") as f:
            f.write("#!/bin/sh\nexit 0\n")
        os.chmod(real, 0o755)
        dst = procman.install_command()
        self.assertEqual(dst, real)   # وُجد ملف تنفيذي — نعتبره معمولاً
        self.assertFalse(os.path.islink(real))
        with open(real, "r", encoding="utf-8") as f:
            self.assertIn("exit 0", f.read())   # لم يُمس أبداً

    def test_fallback_local_bin_outside_termux(self):
        # لا TERMUX_PREFIX/TERMUX_VERSION/PREFIX → السقوط إلى ~/.local/bin
        os.environ.pop("TERMUX_PREFIX", None)
        os.environ.pop("TERMUX_VERSION", None)
        os.environ.pop("PREFIX", None)
        home = os.path.join(self.tmp, "home")
        os.environ["HOME"] = home
        dst = procman.install_command()
        expected = os.path.join(home, ".local", "bin", "eiko")
        self.assertEqual(dst, expected)
        self.assertTrue(os.path.islink(expected))
        self.assertEqual(os.path.realpath(dst),
                         os.path.realpath(os.path.join(HERE, "bin", "eiko")))


class BinEikoWrapperTests(unittest.TestCase):
    """غلاف bin/eiko يحلّ الوصلة الرمزية (readlink -f) ويصل إلى eiko.py من أي مكان."""

    def test_version_runs_through_symlink_outside_repo(self):
        tmp = tempfile.mkdtemp(prefix="eiko_bin_")
        try:
            link = os.path.join(tmp, "eiko")   # يحاكي $PREFIX/bin/eiko خارج المستودع
            os.symlink(os.path.join(HERE, "bin", "eiko"), link)
            env = dict(os.environ)
            env["TERMUX_PREFIX"] = os.path.join(tmp, "usr")
            env.pop("TERMUX_VERSION", None)
            r = subprocess.run(["sh", link, "--version"], capture_output=True,
                               text=True, timeout=120, env=env, cwd=tmp)
            self.assertEqual(r.returncode, 0, r.stderr)
            self.assertIn("eiko", r.stdout.lower())
            self.assertIn("3.1", r.stdout)
        finally:
            shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    unittest.main()
