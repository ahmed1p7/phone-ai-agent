# -*- coding: utf-8 -*-
"""
الوكيل الدائم لإيكو (M2) — إيكو دائماً في الخلفية:

- نقطة نهاية محلية موثقة على 127.0.0.1:8090 (POST /command) بنفس رمز الإقران —
  401 بدونه. هذا هو جسر تسليم الأوامر الذي يستعمله كشف كلمة التنبيه داخل
  تطبيق أندرويد (M3): التطبيق يسمع «يا إيكو»، يسجّل الأمر، ثم يسلّمه هنا.
- نبضات وملف حالة (daemon_status.json) يقرأه --daemon-status.
- كتم الصوت تلقائياً عند بطارية <15% (voice_battery_min في config).
- كل الدوال النقية (حالة/بطارية/تهدئة إعادة التشغيل) قابلة لاختبار بلا هاتف.

المشرف (eiko-daemon.sh) — خارج بايثون — يمسك: قفل الإيقاظ، الإشعار المثبت
مع زر الإيقاف، إعادة تشغيل العملية إن انهجرت (بتهدئة صاعدة وبسقف).
"""
import hmac
import json
import os
import queue
import shutil
import signal
import subprocess
import threading
import time

import http.server

import paths
import secrets_store

HERE = os.path.dirname(os.path.abspath(__file__))
STOP_FILE = os.path.join(HERE, ".eiko_stop")
PID_FILE = os.path.join(HERE, ".daemon.pid")
STATUS_PATH = os.path.join(paths.DATA_DIR, "daemon_status.json")

TOKEN_HEADER = "X-Eiko-Token"

# إصلاح (الجزء 3): SIGTERM كان يُبتلع — المعالج لا يفعل شيئاً وبايثون (PEP 475)
# تعيد time.sleep النوم بعد الإشارة، فكانت python eiko.py --daemon-stop
# ترسل SIGTERM ولا يتوقف الوكيل إلا عبر ملف التوقف فقط. الآن الإشارة ترفع
# حدثاً تفحصه الحلقة وتتوقف فوراً بنظافة.
TERM_EVENT = threading.Event()


def handle_sigterm(signum, frame):
    """معالج SIGTERM — يرفع حدث التوقف للتحقق في حلقة الوكيل (دالة قابلة للاختبار)"""
    TERM_EVENT.set()


# إصلاح (الجزء 3): حد أقصى لحجم جسم الطلب — Content-Length بلا حد كان يسمح
# لطلب محلي ضخم بمصّ الذاكرة (8MB تتصف استخدامنا: صوت 8 ثوان ≈ 0.5MB)
MAX_BODY_BYTES = 8 * 1024 * 1024


# ================= حالة الوكيل =================

def write_status(**fields):
    """دمج حقول في ملف الحالة (مع ختم زمني) — لا يفشل أبداً"""
    st = read_status()
    st.update(fields)
    st["ts"] = time.time()
    try:
        os.makedirs(paths.DATA_DIR, exist_ok=True)
        with open(STATUS_PATH, "w", encoding="utf-8") as f:
            json.dump(st, f, ensure_ascii=False)
    except Exception:
        pass
    return st


def read_status():
    """قراءة ملف الحالة — قاموس فارغ عند غيابه/تلفه"""
    try:
        with open(STATUS_PATH, "r", encoding="utf-8") as f:
            st = json.load(f)
            return st if isinstance(st, dict) else {}
    except Exception:
        return {}


def pid_alive(pid):
    """هل العملية حية؟ (بلا إشارة — kill(pid, 0))"""
    try:
        os.kill(int(pid), 0)
        return True
    except (TypeError, ValueError, OSError):
        return False


def touch_stop():
    """ملف التوقف — يراه المشرف والوكيل فينهيان بترتيب"""
    try:
        with open(STOP_FILE, "w", encoding="utf-8") as f:
            f.write("stop")
    except Exception:
        pass


def stop_requested():
    try:
        return os.path.exists(STOP_FILE)
    except Exception:
        return False


def clear_stop():
    try:
        os.remove(STOP_FILE)
    except OSError:
        pass


# ================= البطارية (M2/M3) =================

def parse_battery(text):
    """قراءة النسبة من JSON الخاص بـ termux-battery-status — دالة نقية"""
    try:
        pct = json.loads(text).get("percentage")
        return int(float(pct))
    except Exception:
        return None


def battery_pct(timeout=10):
    """النسبة الآن عبر termux-battery-status — None عند غياب الأداة"""
    if not shutil.which("termux-battery-status"):
        return None
    try:
        out = subprocess.run(["termux-battery-status"], capture_output=True,
                             text=True, timeout=timeout)
        return parse_battery(out.stdout or "")
    except Exception:
        return None


def voice_paused(pct, threshold=15):
    """كتم الصوت عند بطارية منخفضة (M2) — وكلمة التنبيه معطلة كذلك (M3)"""
    if pct is None:
        return False
    return pct < threshold


# ================= تهدئة إعادة تشغيل المشرف =================

def restart_delay(prev_delay, ran_seconds, base=5, cap=3600):
    """
    تهدئة صاعدة بين إعادات التشغيل (حماية من دوران الانهيار):
    - العملية صحِبت فوق دقيقتين → إعادة الضبط للأساس (انهيار جديد وليس دوراناً).
    - انهارت بسرعة → ضاعف التهدئة بسقف ساعة.
    """
    if ran_seconds >= 120:
        return int(base)
    d = prev_delay * 2
    if d > cap:
        d = cap
    return max(int(d), int(base))


# ================= نقطة نهاية الأوامر =================

class _CommandHandler(http.server.BaseHTTPRequestHandler):
    """كل مسار يتطلب ترويسة رمز الإقران — 401 بدونها (نفس قاعدة تطبيق أندرويد)"""

    def _authorized(self):
        expected = secrets_store.get_control_token()
        provided = self.headers.get(TOKEN_HEADER)
        if not expected or not provided:
            return False
        # مقارنة بزمن ثابت — نفس مبدأ TokenGate في تطبيق أندرويد
        return hmac.compare_digest(str(expected).encode("utf-8"),
                                   str(provided).encode("utf-8"))

    def _reply(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if not self._authorized():
            self._reply(401, {"ok": False, "error": "unauthorized — أضف ترويسة X-Eiko-Token"})
            return
        if self.path.rstrip("/") in ("/status",):
            st = dict(read_status())
            st["ok"] = True
            self._reply(200, st)
        else:
            self._reply(404, {"ok": False, "error": "unknown path"})

    def do_POST(self):
        if not self._authorized():
            self._reply(401, {"ok": False, "error": "unauthorized — أضف ترويسة X-Eiko-Token"})
            return
        if self.path.rstrip("/") != "/command":
            self._reply(404, {"ok": False, "error": "unknown path"})
            return
        try:
            length = int(self.headers.get("Content-Length") or 0)
            if length > MAX_BODY_BYTES:
                self._reply(400, {"ok": False, "error": "body too large — الحد {} بايت".format(MAX_BODY_BYTES)})
                return
            body = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
        except Exception:
            self._reply(400, {"ok": False, "error": "invalid json"})
            return
        text = str(body.get("text", "")).strip()
        audio_b64 = str(body.get("audio_base64_wav", "") or "")
        # M3 — أمر مسجل من التطبيق (بلا نص): فك الصوت وفرّغه بمحرك الملفات
        if not text and audio_b64:
            try:
                import base64 as _b64
                wav = os.path.join(paths.DATA_DIR, "command_in.wav")
                with open(wav, "wb") as f:
                    f.write(_b64.b64decode(audio_b64))
                import asr
                text, engine_used = asr.transcribe_file(wav)
                if text:
                    print("أمر صوتي وارد من التطبيق ({}): {}".format(engine_used, text))
                else:
                    print("تعذر تفريغ الأمر الصوتي الوارد — لا محرك ملفات متاح "
                          "(ثبّت vosk أو whisper.cpp في Termux)")
            except Exception as e:
                print("فشل فك الأمر الصوتي الوارد: {}".format(e))
        if not text:
            self._reply(400, {"ok": False, "error": "empty text"})
            return
        enqueue = getattr(self.server, "enqueue", None)
        if enqueue is None:
            self._reply(500, {"ok": False, "error": "daemon not ready"})
            return
        enqueue(text)
        self._reply(200, {"ok": True, "queued": True})

    def log_message(self, *args):
        pass  # نكتم سجل الخادم


def make_server(on_enqueue, port=0):
    """خادم الأوامر على 127.0.0.1 فقط — on_enqueue(text) يُستدعى فور الاستلام"""
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", port), _CommandHandler)
    srv.enqueue = on_enqueue
    return srv


# ================= حلقة الوكيل الدائم =================

def run_daemon(on_command, port=8090, tick=30.0, status_extra=None):
    """
    حلقة الوكيل الدائم (M2):
    - خادم الأوامر في خيط + عامل واحد ينفذ الأوامر بالتسلسل.
    - نبضة كل tick: حالة/بطارية/اتصال التطبيق في ملف الحالة.
    - يتوقف نظيفاً عند ملف التوقف أو SIGTERM.
    """
    cmds = queue.Queue()
    counter = {"done": 0}

    def _enqueue(text):
        cmds.put(text)

    server = make_server(_enqueue, port=port)
    actual_port = server.server_address[1]
    worker_stop = threading.Event()

    def _worker():
        while not worker_stop.is_set():
            try:
                text = cmds.get(timeout=1)
            except queue.Empty:
                continue
            try:
                on_command(text)
            except Exception as e:
                print("خطأ في تنفيذ أمر وارد: {}".format(e))
            counter["done"] += 1

    threading.Thread(target=_worker, daemon=True).start()
    threading.Thread(target=server.serve_forever, daemon=True).start()

    write_status(running=True, pid=os.getpid(), port=actual_port,
                 started_at=time.time(), commands_done=0, battery_pct=None,
                 voice_paused=False, **(status_extra or {}))
    clear_stop()

    battery_cache = None
    battery_at = 0.0
    stopped = False

    try:
        signal.signal(signal.SIGTERM, handle_sigterm)
    except Exception:
        pass

    print("الوكيل الدائم يعمل — الأوامر تُستقبل على 127.0.0.1:{} (برمز الإقران)".format(actual_port))
    try:
        while not stopped:
            if stop_requested() or TERM_EVENT.is_set():
                stopped = True
                break
            # البطارية كل 5 دقائق
            if time.time() - battery_at > 300:
                battery_cache = battery_pct()
                battery_at = time.time()
            try:
                app_ok = bool(phone.ping().get("ok"))
            except Exception:
                app_ok = False
            write_status(running=True, pid=os.getpid(), port=actual_port,
                         battery_pct=battery_cache,
                         voice_paused=voice_paused(battery_cache),
                         app_connected=app_ok,
                         commands_done=counter["done"])
            time.sleep(tick)
    except KeyboardInterrupt:
        pass
    finally:
        worker_stop.set()
        try:
            server.shutdown()
        except Exception:
            pass
        clear_stop()
        write_status(running=False, pid=os.getpid(), stopped_at=time.time(),
                      commands_done=counter["done"])
        print("أُوقف الوكيل الدائم.")
    return counter["done"]
