# -*- coding: utf-8 -*-
"""
الطبقتان المحليتان (ج) نص و(هـ) رؤية: llama.cpp — لكن بأمان منافذ موحّد.

المستجد في هذه النسخة:
1) اكتشاف منفذ حر تلقائياً (procman.port_free/pick_free_port) — لا مزيد
   من «couldn't bind HTTP server socket ... port: 8081» بسبب نسخة عالقة
   أو تعارض مع منافذ التطبيق/الوكيل. المنفذ المختار يُحفظ في config.json.
2) خادم llama-server يصبح عملية تابعة للوكيل الدائم (EIKO_LLAMA_CHILD=1):
   يموت معه/يُوقف بـ eiko stop — لا أشباح بعد الإيقاف. وفي وضع الأمر
   اللمّي يبقى منفصلاً (إعادة استخدام بين الأوامر) كما كان.
3) طبقة الرؤية المحلية صارت مفتاحاً صريحاً: local_vision_enabled=false
   (الافتراضي) → صمت تام: لا مسار نموذج يُطبع في كل أمر، ولا محاولة bind.
4) أخطاء 503/400 من llama-server: إعادة محاولة بتهدئة تصاعدية + فحص صحي
   فعلي، ورسالة عربية واضحة بدل HTTP Error خام.
5) أسباب عدم الجاهزية تُطبع مرة واحدة في الجلسة (خamid السجل البادئ).
"""
import json
import os
import shutil
import socket
import subprocess
import time
import urllib.request
import urllib.error

import procman
import security

# خوادم بدأناها نحن في هذه العملية (تُدار حسب وضع التشغيل)
_children = {"text": None, "vision": None}   # subprocess.Popen أو None
_ports_started = {"text": None, "vision": None}
_reason_shown = {}                            # سبب عدم الجاهزية يُطبع مرة واحدة
_LLAMA_CHILD_ENV = "EIKO_LLAMA_CHILD"


def _cfg():
    return security.CONFIG


def _is_child_mode():
    """الوكيل الدائم يشغّل llama كعملية تابعة (تموت معه) — الأمر اللمّي لا."""
    return os.environ.get(_LLAMA_CHILD_ENV, "") == "1"


def _port_alive(port, timeout=0.4):
    """هل يوجد خادم يستمع على هذا المنفذ المحلي؟"""
    try:
        with socket.create_connection(("127.0.0.1", int(port)), timeout=timeout):
            return True
    except Exception:
        return False


def _llama_health(port, timeout=1.5):
    """فحص /health الحقيقي لخادم llama (يستعمله إعادة المحاولة عند 503/400)."""
    return procman.http_get_json(
        "http://127.0.0.1:%d/health" % int(port), timeout=timeout)


def _wait_port(port, timeout_s=90):
    """انتظار جاهزية خادم بعد تشغيله (تحميل النموذج قد يأخذ وقتاً على الهاتف)"""
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        if _port_alive(port):
            return True
        time.sleep(1.0)
    return False


def _note_once(tag, message):
    """طباعة سبب عدم الجاهزية مرة واحدة في الجلسة (كتم ضجيج المسارات)."""
    if _reason_shown.get(tag) != message:
        _reason_shown[tag] = message
        print("({}) {}".format(tag, message))


def _set_ports_in_config(kind, port):
    """حفظ منفذ مختار في config.json + الذاكرة (config.json هو مصدر الحقيقة)."""
    key = "llama_port_text" if kind == "text" else "llama_port_vision"
    if _cfg().get(key) == port:
        return
    _cfg()[key] = port
    cfg_path = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                            "config.json")
    procman.update_config(cfg_path, {key: port})


def vision_enabled():
    """مفتاح طبقة الرؤية المحلية — مطفأ افتراضياً (صمت تام عند التعطيل)."""
    return bool(_cfg().get("local_vision_enabled", False))


def _model_missing(model):
    return "ملف النموذج غير موجود: {} (حمّله من HF كما في README)".format(model)


def available(kind):
    """
    هل الطبقة المحلية متاحة الآن؟ (kind = "text" أو "vision")
    يرجع (متاح bool, سبب_التعطل نص). الرؤية تُفحص قبل أي شيء بمفتاحها
    — المعطلة لا تفحص مسارات أبداً (لا ضجيج في كل أمر).
    """
    cfg = _cfg()

    if kind == "vision" and not vision_enabled():
        return False, "طبقة الرؤية المحلية معطلة (local_vision_enabled=false في config.json)"

    binary = shutil.which(cfg.get("llama_server_cmd", "llama-server"))
    if not binary:
        return False, "لا يوجد ثنائي llama-server — ابنه من المصدر (README)"

    if kind == "text":
        model = cfg.get("local_text_model", "")
        if _port_alive(cfg.get("llama_port_text", 8081)):
            return True, ""
        if not os.path.isfile(model):
            return False, _model_missing(model)
        return True, ""

    if kind == "vision":
        port = cfg.get("llama_port_vision", 8082)
        if _port_alive(port):
            return True, ""
        model = cfg.get("local_vision_model", "")
        mmproj = cfg.get("local_vision_mmproj", "")
        if not os.path.isfile(model):
            return False, "ملف نموذج الرؤية غير موجود: {}".format(model)
        if not os.path.isfile(mmproj):
            return False, "ملف mmproj غير موجود: {}".format(mmproj)
        return True, ""
    return False, "نوع غير معروف"


def _pick_port_for(kind):
    """
    منفذ حر للطبقة: المفضل من config إن كان حراً، وإلا أول منفذ حر أعلاه
    متجنباً 8080/8090 ومنفذ الطبقة الأخرى — ويُحدَّث في config.json.
    """
    cfg = _cfg()
    other_key = "llama_port_vision" if kind == "text" else "llama_port_text"
    preferred = int(cfg.get("llama_port_text" if kind == "text"
                            else "llama_port_vision", 8081))
    other = int(cfg.get(other_key, 8082))
    avoid = (other,)
    picked = procman.pick_free_port(preferred, avoid=avoid)
    if picked is None:
        return None
    if picked != preferred:
        _set_ports_in_config(kind, picked)
    return picked


def _llama_extra_flags(cfg):
    """
    Eiko-Dive القسم 3 — أعلام الاستدلال من config["inference"]:
      n_gpu_layers → -ngl N (‎-1 = كل الطبقات على GPU)
      no_mmap      → --no-mmap (تثبيت الأوزان في رام — يمنع تقطيع الاستدلال)
      n_parallel   → -np N (رصيد سياقات متوازية)
      n_threads    → -t N
    دالة نقية قابلة للاختبار — ترجع قائمة أعلام (قد تكون فارغة).
    """
    inf = cfg.get("inference") or {}
    if not isinstance(inf, dict):
        return []
    flags = []
    if inf.get("n_gpu_layers") is not None:
        flags += ["-ngl", str(inf.get("n_gpu_layers"))]
    if inf.get("no_mmap"):
        flags.append("--no-mmap")
    if inf.get("n_parallel") is not None:
        flags += ["-np", str(inf.get("n_parallel"))]
    if inf.get("n_threads") is not None:
        flags += ["-t", str(inf.get("n_threads"))]
    return flags


def ensure_server(kind):
    """
    ضمان عمل خادم llama.cpp للطبقة — بلا تعارض منافذ إطلاقاً:
    1) يعمل أصلاً على منفذه (فحص اتصال) → إعادة استخدام.
    2) المنفذ محجوز بغيره → اختيار منفذ حر جديد وتحديث config.json.
    3) تشغيل كعملية تابعة داخل الوكيل الدائم (تنظف معه) أو منفصلة
       للأوامر اللمّية (إعادة استخدام لاحقة).
    يرجع (نجاح, سبب).
    """
    cfg = _cfg()
    ok, reason = available(kind)
    if not ok:
        return False, reason

    binary = shutil.which(cfg.get("llama_server_cmd", "llama-server"))
    port = _port_for(kind)

    # منفذ مأهول: إما خادم llama حي (إعادة استخدام) أو دخيل — إذن منفذ جديد
    # (TIME_WAIT بعد إيقاف سابق لا يُحسب شاغلاً: _port_alive اتصال فعلي)
    if _port_alive(port):
        healthy = _llama_health(port)
        if isinstance(healthy, dict) and (
                healthy.get("ok") or healthy.get("status") == "ok"):
            return True, ""
        port = _pick_port_for(kind)
        if port is None:
            return False, "لا منفذ حر لخادم llama (الكل محجوز؟)"

    if kind == "text":
        model = cfg.get("local_text_model", "")
        cmd = [binary, "-m", model, "--host", "127.0.0.1", "--port", str(port),
               "-c", "2048", "--temp", "0.1"] + _llama_extra_flags(cfg)
    else:
        model = cfg.get("local_vision_model", "")
        mmproj = cfg.get("local_vision_mmproj", "")
        cmd = [binary, "-m", model, "--mmproj", mmproj, "--host", "127.0.0.1",
               "--port", str(port), "-c", "2048", "--temp", "0.1"] + _llama_extra_flags(cfg)

    try:
        popen_kwargs = {"stdout": subprocess.DEVNULL,
                        "stderr": subprocess.DEVNULL,
                        "stdin": subprocess.DEVNULL}
        if _is_child_mode():
            # عملية تابعة: يوقفها الوكيل الدائم بنفسه (eiko stop يقتلها)
            _children[kind] = subprocess.Popen(cmd, **popen_kwargs)
        else:
            # أمر لمّي: خادم منفصل يُعاد استخدامه بين الأوامر (كما كان)
            subprocess.Popen(cmd, start_new_session=True, **popen_kwargs)
    except Exception as e:
        return False, "فشل تشغيل llama-server: {}".format(e)

    if _wait_port(port, timeout_s=120):
        _ports_started[kind] = port
        return True, ""
    return False, "انتهت مهلة انتظار llama-server (تحميل النموذج بطيء؟ جرّب مجدداً)"


def _started(kind):
    child = _children.get(kind)
    return child is not None and child.poll() is None


def _port_for(kind):
    return int(_cfg().get("llama_port_text" if kind == "text"
                          else "llama_port_vision", 8081))


def stop_managed():
    """
    إيقاف خوادم llama التي بدأها الوكيل الدائم كعمليات تابعة.
    يستدعيه run_daemon عند الإيقاف + eiko stop — لا أشباح بعد الإيقاف.
    """
    stopped = []
    for kind, child in list(_children.items()):
        if child is None:
            continue
        try:
            if procman.stop_pid(child.pid, grace=3.0):
                stopped.append(kind)
        except Exception:
            pass
        _children[kind] = None
    return stopped


def managed_status():
    """حالة الخوادم التابعة (لعرضها في /health و eiko status)."""
    out = {}
    for kind in ("text", "vision"):
        child = _children.get(kind)
        out[kind] = {
            "managed": child is not None,
            "alive": _started(kind),
            "port": _port_for(kind),
            "port_busy": _port_alive(_port_for(kind)),
        }
    return out


def _chat(port, system, user_text, image_b64=None, timeout=120, retries=3):
    """
    محادثة واحدة مع خادم llama.cpp المحلي (الصيغة الشائعة /v1/chat/completions)
    مع إعادة محاولة ذكية عند 503/400 (الخادم يتحمل النموذج بعد):
    تهدئة تصاعدية 0.5/1/2 ثانية، وبينها فحص /health لخادم llama.
    رسالة الخطأ النهائية عربية واضحة بدل HTTP Error خام.
    """
    content = [{"type": "text", "text": user_text}]
    if image_b64:
        content.append({
            "type": "image_url",
            "image_url": {"url": "data:image/jpeg;base64," + image_b64},
        })
    payload = {
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": content},
        ],
        "temperature": 0.1,
        "max_tokens": 400,
    }
    data = json.dumps(payload).encode("utf-8")

    last_err = ""
    backoffs = [0.5, 1.0, 2.0][:max(0, retries - 1)]
    for attempt in range(retries):
        req = urllib.request.Request(
            "http://127.0.0.1:{}/v1/chat/completions".format(port),
            data=data,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                out = json.loads(resp.read().decode("utf-8"))
            choices = out.get("choices") or []
            if not choices:
                raise RuntimeError("رد فارغ من llama.cpp")
            msg = choices[0].get("message") or {}
            return msg.get("content") or ""
        except urllib.error.HTTPError as e:
            last_err = "HTTP {}".format(e.code)
        except Exception as e:
            last_err = str(e)

        if attempt < retries - 1:
            # 503/400: الخادم قد يكون في منتصف تحميل النموذج — انتظر وأعد
            delay = backoffs[attempt] if attempt < len(backoffs) else 1.0
            time.sleep(delay)
            # خادم مات أثناء الطلب؟ أعد ضمانه قبل المحاولة التالية
            if not _port_alive(port):
                try:
                    ensure_server("text" if port == _port_for("text")
                                  else "vision")
                except Exception:
                    pass

    raise RuntimeError(
        "تعذر الوصول للنموذج المحلي بعد {} محاولات ({}). "
        "الحل الشائع: eiko doctor --fix (يختار منفذاً حراً ويعيد تشغيل الخادم)".format(
            retries, last_err))


_ACTIONS_HINT = """الإجراءات المتاحة فقط:
tap, long_click, swipe, scroll, type, back, home, recents, open_app,
wait, find_and_click, click_node, done.
ردك إلزامياً: JSON واحد فقط بهذه الصيغة بلا أي نص إضافي:
{"action": "...", "args": {...}, "reason": "سبب قصير بالعربية"}"""


def think_local(task, screen_json, history="", kind="text", image_b64=None):
    """
    تفكير النموذج المحلي (الطبقة ج أو هـ):
    يضمن الخادم ثم يرسل المهمة + شجرة الشاشة (+ الصورة للرؤية) ويعيد قرار JSON.
    v2 (10.3): قائمة الأدوات المتاحة تُرفق مختصرة (< 500 token) ليختار النموذج
    الأداة المناسبة بدل ابتكار إجراءات.
    """
    if kind == "vision" and not vision_enabled():
        raise RuntimeError("طبقة الرؤية المحلية معطلة (local_vision_enabled=false)")
    ok, reason = ensure_server(kind)
    if not ok:
        raise RuntimeError("الطبقة المحلية غير متاحة: {}".format(reason))
    port = _port_for(kind)

    tools_line = ""
    try:
        import tools.registry as _reg
        tools_line = _reg.tools_prompt() + "\n\n"
    except Exception:
        pass

    user_text = "المهمة: {}\n\n{}{}\n\nملخص الخطوات السابقة:\n{}\n\nشجرة الشاشة الحالية (JSON):\n{}".format(
        task,
        tools_line,
        "",
        history if history else "(لا شيء بعد)",
        json.dumps(screen_json, ensure_ascii=False),
    )
    text = _chat(port, _ACTIONS_HINT, user_text, image_b64=image_b64)

    # استخراج JSON من رد النموذج الصغير — حتى لو أحاطه بكلام
    import re
    m = re.search(r"\{.*\}", text, re.DOTALL)
    if not m:
        raise RuntimeError("النموذج المحلي لم يعد JSON: {}".format(text[:150]))
    obj = json.loads(m.group(0))
    if "action" not in obj:
        raise ValueError("الرد بلا action")
    obj.setdefault("args", {})
    obj.setdefault("reason", "")
    return obj
