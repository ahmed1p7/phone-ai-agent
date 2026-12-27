# -*- coding: utf-8 -*-
"""
procman — مدير العمليات والمنافذ الموحّد لإيكو (بلا أدوات محظورة).

المشكلة: أندرويد يمنع قراءة /proc/net/tcp فتفشل ss/netstat/lsof/fuser
بـ «Permission denied»، وكانت تعارضات 8080/8081/8090 تُكتشف متأخرة
فقط عند فشل الربط الفعلي.

الحل هنا (كل شيء بمكتبة بايثون القياسية فقط):
- port_free()      : محاولة bind فعلية على 127.0.0.1 — الحكم الوحيد الصادق
                     على «هل أستطيع الربط على هذا المنفذ؟».
- pick_free_port() : أول منفذ حر ≥ المفضل، متجنباً منافذ معروفة محجوزة.
- pids_matching()   : مسح /proc/<pid>/cmdline (عمليات المستخدم نفسه — مسموح
                     في أندرويد) للعثور على نسخ eiko/llama-server عالقة،
                     بدل الاعتماد على ps/pkill ذوي الصيغ المتباينة.
- stop_pid()       : SIGTERM → مهلة → SIGKILL → تحقق نهائي أن العملية ماتت.
- wait_http_ok()   : انتظار جاهزية /health فعلياً (لا نعلن «جاهز» قبلها).
- update_config()  : تعديل config.json ذرياً مع حفظ بقية المفاتيح.

لا يعتمد الوحدة على أي أداة نظام، وتعمل في Termux وفي بيئة الاختبار
(خادم CI) على السواء — لذلك يغطيها test_procman.py بالكامل.
"""
import json
import os
import signal
import socket
import time
import urllib.request
import urllib.error

# منافذ لا يختارها eiko أبداً لنفسه ولا لخوادم llama:
# 8080 = خادم تطبيق إيكو (اليد والعين)، 8090 = الوكيل الافتراضي.
RESERVED_PORTS = (8080, 8090)


# ================= المنافذ =================

def port_free(port, host="127.0.0.1"):
    """
    هل يمكن الربط على المنفذ الآن؟ محاولة bind فعلية (SO_REUSEADDR مطفأ
    حتى لا نخدع أنفسنا: منفذ يسمح بالربط المشترك ليس حراً لخادم HTTP).
    """
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 0)
        except OSError:
            pass
        s.settimeout(0.5)
        try:
            s.bind((host, int(port)))
            return True
        finally:
            s.close()
    except OSError:
        return False
    except Exception:
        return False


def port_serving(port, host="127.0.0.1", timeout=0.4):
    """
    هل يوجد خادم يستمع ويقبل اتصالاً فعلاً؟ (فحص اتصال TCP).
    هذا — وليس فحص bind — هو الحكم الصحيح لـ «المنفذ محجوز بخادم»:
    بعد إيقاف خادم تترك اتصالاته القديمة TIME_WAIT يمنع الربط لدقائق،
    لكن لا أحد يخدم عليه — فلا يجب أن يظن الوكيل أن المنفذ «محجوز».
    """
    try:
        s = socket.create_connection((host, int(port)), timeout=timeout)
        s.close()
        return True
    except Exception:
        return False


def port_busy(port, host="127.0.0.1"):
    """عكس port_free بدلالة الخدمة: يوجد خادم يخدم على المنفذ؟"""
    return port_serving(port, host)


def pick_free_port(preferred, avoid=(), lo=1024, hi=65535):
    """
    أول منفذ حر: يبدأ بالمفضل ثم يصعد واحداً واحداً، متجنباً avoid
    (منافذ أخرى اخترناها لتو) والمنافذ المحجوزة للتطبيق/الوكيل.
    يرجع int أو None إن لم يجد شيئاً (شبه مستحيل عملياً).
    """
    skip = set(RESERVED_PORTS) | set(int(p) for p in avoid)
    candidates = [int(preferred)] + list(range(int(preferred) + 1, hi + 1))
    for p in candidates:
        if p in skip or p < lo:
            continue
        if port_free(p):
            return p
    # مسح نزولي احتياطي إن كان المفضل قرب السقف
    for p in range(lo, int(preferred)):
        if p not in skip and port_free(p):
            return p
    return None


# ================= العمليات (بلا ps/pkill) =================

def pid_alive(pid):
    """
    هل العملية حية فعلاً؟ (يعمل في Termux لأنها عملية المستخدم).
    الزومبي (ماتت ولم يستلمها الأب بعد) ليست حية — وإن ظل لها /proc —
    لولا هذا الفحص لكان stop_pid يظن أن العملقة «ما زالت حية» بعد SIGKILL.
    """
    try:
        pid = int(pid)
    except (TypeError, ValueError):
        return False
    if pid <= 0:
        return False
    stat_path = "/proc/%d/stat" % pid
    try:
        with open(stat_path, "r", encoding="ascii", errors="replace") as f:
            content = f.read()
        # البنية: pid (comm) state ppid ... — نأخذ الحقل بعد آخر قوس
        tail = content.rpartition(")")[2].strip()
        state = tail.split(" ", 1)[0] if tail else ""
        if state == "Z":
            return False
        return True
    except FileNotFoundError:
        return False
    except Exception:
        return os.path.exists("/proc/%d" % pid)


def read_cmdline(pid):
    """سطر أوامر العملية (NUL-مفصول) — نص فارغ عند عدم القدرة على القراءة."""
    try:
        with open("/proc/%d/cmdline" % int(pid), "rb") as f:
            raw = f.read()
        return raw.decode("utf-8", errors="replace").replace("\x00", " ").strip()
    except Exception:
        return ""


def pids_matching(needle):
    """
    كل PID لعملية المستخدم يحتوي needle في سطر أوامرها.
    بديل ps/pkill المتعثر في أندرويد: مسح /proc مباشرة.
    (استثناء ذاتياً: العملية الحالية — لا ننتحر.)
    """
    me = os.getpid()
    found = []
    try:
        entries = os.listdir("/proc")
    except OSError:
        return found
    for entry in entries:
        if not entry.isdigit():
            continue
        pid = int(entry)
        if pid == me:
            continue
        cmd = read_cmdline(pid)
        if needle in cmd:
            found.append(pid)
    return found


def stop_pid(pid, grace=5.0):
    """
    إيقاف موثوق: SIGTERM → مهلة grace → SIGKILL → تحقق نهائي.
    يرجع True فقط إن ماتت العملية فعلاً (أو كانت ميتة أصلاً).
    """
    try:
        pid = int(pid)
    except (TypeError, ValueError):
        return False
    if pid <= 1 or pid == os.getpid():
        return False
    if not pid_alive(pid):
        return True
    try:
        os.kill(pid, signal.SIGTERM)
    except OSError:
        pass
    deadline = time.time() + float(grace)
    while time.time() < deadline:
        if not pid_alive(pid):
            return True
        time.sleep(0.4)
    try:
        os.kill(pid, signal.SIGKILL)
    except OSError:
        pass
    time.sleep(0.5)
    return not pid_alive(pid)


def stop_matching(needle, grace=5.0):
    """إيقاف كل عملية تطابق needle — يرجع قائمة ما أُوقف فعلاً."""
    stopped = []
    for pid in pids_matching(needle):
        if stop_pid(pid, grace=grace):
            stopped.append(pid)
    return stopped


def stop_stale_eiko(grace=4.0):
    """إيقاف كل نسخة وكيل عالقة (eiko.py --daemon) غير العملية الحالية."""
    return stop_matching("eiko.py --daemon", grace=grace)


def stop_stale_llama(grace=4.0):
    """إيقاف كل خادم llama-server عالق (لا نريد نسختين تتنازعان منفذاً)."""
    return stop_matching("llama-server", grace=grace)


# ================= HTTP / جاهزية =================

def http_get_json(url, timeout=2.0):
    """GET JSON — يرجع القاموس أو {error:...} (لا يرفع استثناء أبداً)."""
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "eiko-procman"})
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        return {"error": "HTTP %d" % e.code}
    except Exception as e:
        return {"error": str(e)}


def wait_http_ok(url, timeout_s, interval=0.5):
    """
    انتظار جاهزية حقيقية: يرجع (True, snapshot) عند أول رد ok،
    أو (False, error) عند انتهاء المهلة — الإشعار لا يقول «جاهز» قبل هذا.
    """
    deadline = time.time() + float(timeout_s)
    last_err = "لم يُجب بعد"
    while time.time() < deadline:
        snap = http_get_json(url, timeout=2.0)
        if isinstance(snap, dict) and snap.get("ok"):
            return True, snap
        if isinstance(snap, dict) and snap.get("error"):
            last_err = str(snap["error"])
        time.sleep(interval)
    return False, last_err


# ================= config.json =================

def update_config(path, updates):
    """
    تعديل config.json محفوظاً بقية المفاتيح: يكتب مؤقتاً ثم يستبدل ذرياً.
    يرجع القاموس الجديد (أو None عند الفشل — لا نعطب config قائماً).
    """
    try:
        with open(path, "r", encoding="utf-8") as f:
            cfg = json.load(f)
    except Exception:
        cfg = {}
    try:
        cfg.update(updates)
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(cfg, f, ensure_ascii=False, indent=2)
        os.replace(tmp, path)
        return cfg
    except Exception:
        return None


def load_config(path):
    """قراءة config.json (قاموس فارغ عند الغياب — لا استثناء)."""
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


# ================= تثبيت أمر eiko في PATH (v3.1) =================

def _termux_prefix():
    """
    بادئة Termux ($PREFIX) أو None خارج Termux.
    TERMUX_PREFIX الصريح أولاً (تضبطه الاختبارات)، ثم كشف TERMUX_VERSION،
    ثم متغير PREFIX إن دلّ على بادئة Termux فعلية (تنتهي بـ .../usr).
    """
    explicit = os.environ.get("TERMUX_PREFIX")
    if explicit:
        return explicit
    if os.environ.get("TERMUX_VERSION"):
        return "/data/data/com.termux/files/usr"
    p = os.environ.get("PREFIX", "")
    if p and os.path.basename(os.path.normpath(p)) == "usr" and os.path.isdir(p):
        return p
    return None


def command_install_dir():
    """
    دليل تثبيت وصلة «eiko»:
    - Termux: $PREFIX/bin — داخل PATH افتراضياً، فيعمل الأمر فوراً في نفس
      الجلسة بلا تعديل أي ملف shell (بلا bashrc على الإطلاق).
    - خارج Termux (اختبارات/تطوير): ~/.local/bin (ننشئه إن غاب).
    """
    prefix = _termux_prefix()
    if prefix:
        cand = os.path.join(prefix, "bin")
        try:
            os.makedirs(cand, exist_ok=True)
        except Exception:
            pass
        if os.path.isdir(cand):
            return cand
    local_bin = os.path.join(os.path.expanduser("~"), ".local", "bin")
    try:
        os.makedirs(local_bin, exist_ok=True)
    except Exception:
        pass
    return local_bin


def install_command():
    """
    تثبيت أمر «eiko» في PATH: وصلة رمزية <bin>/eiko ← bin/eiko داخل المستودع
    (يجب أن يظل bin/eiko قادراً على حلّ الوصلة — انظر readlink -f فيه).
    - idempotent: وصلة قائمة تُحدَّث لموقع المستودع الحالي (بعد git pull/نقل).
    - ملف حقيقي مكان الوصلة لا يُمس أبداً: إن كان تنفيذياً نعتبر التثبيت
      معمولاً من قبل (يدوي)، وإن لم يكن → None (لا نكسر شيئاً وضعه المستخدم).
    يرجع مسار الوصلة عند النجاح، أو None عند التعذر.
    """
    here = os.path.dirname(os.path.abspath(__file__))
    src = os.path.join(here, "bin", "eiko")
    if not os.path.isfile(src):
        return None
    dst_dir = command_install_dir()
    dst = os.path.join(dst_dir, "eiko")
    try:
        if os.path.lexists(dst) and not os.path.islink(dst):
            return dst if os.access(dst, os.X_OK) else None
        if os.path.islink(dst):
            os.remove(dst)
        try:
            os.chmod(src, 0o755)
        except Exception:
            pass
        os.symlink(os.path.realpath(src), dst)
        return dst
    except Exception:
        return None


# ================= إصلاح البيئة (خطوة 1 من eiko start) =================

def which(binary):
    """أين الثنائي؟ (PATH فقط — بلا استدعاءات shell)."""
    try:
        path_env = os.environ.get("PATH", "")
        for d in path_env.split(os.pathsep):
            if not d:
                continue
            candidate = os.path.join(d, binary)
            if os.path.isfile(candidate) and os.access(candidate, os.X_OK):
                return candidate
    except Exception:
        pass
    return None


def env_fix(config_path=None):
    """
    إصلاحات بيئة Termux الشائعة، كل واحدة مستقلة (فشلها لا يوقف الباقي):
    - termux-wake-lock (منع نوم المعالج أثناء الوكيل) إن وُجد الثنائي.
    - allow-external-apps=true في ~/.termux/termux.properties (يتطلبه
      زر «تشغيل إيكو» في التطبيق عبر RUN_COMMAND) — يضيفه إن غاب.
    يرجع قائمة نصوص بالإجراءات المنفذة (تعرض في eiko start).
    """
    actions = []

    lock = which("termux-wake-lock")
    if lock:
        try:
            import subprocess
            subprocess.run([lock], capture_output=True, timeout=5)
            actions.append("قفل الإيقاظ مفعّل (termux-wake-lock)")
        except Exception:
            pass

    props_path = os.path.join(os.path.expanduser("~"),
                              ".termux", "termux.properties")
    try:
        existing = ""
        if os.path.isfile(props_path):
            with open(props_path, "r", encoding="utf-8", errors="replace") as f:
                existing = f.read()
        if "allow-external-apps" not in existing:
            os.makedirs(os.path.dirname(props_path), exist_ok=True)
            with open(props_path, "a", encoding="utf-8") as f:
                if existing and not existing.endswith("\n"):
                    f.write("\n")
                f.write("allow-external-apps=true\n")
            actions.append(
                "أُضيف allow-external-apps=true إلى ~/.termux/termux.properties "
                "(يتطلبه زر «تشغيل إيكو» من التطبيق)")
    except Exception:
        pass

    return actions
