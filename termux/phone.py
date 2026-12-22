# -*- coding: utf-8 -*-
"""
جسر الاتصال بين وكيل إيكو في Termux وتطبيق أندرويد (اليد والعين).
كل الاتصال محلي عبر HTTP على 127.0.0.1:8080 — لا يخرج من الهاتف إطلاقاً.

شجرة العناصر هي المصدر الأساسي للمعلومات (قاعدة السرعة رقم 1):
- screen()         → ui_tree + active_package + activity + size (بلا صورة)
- screenshot()     → لقطة JPEG base64 محجوبة الحساس — فقط عند فشل الشجرة أو
                    بطلب صريح (قاعدة السرعة رقم 3).
لا يحتاج أي مكتبة خارجية — مكتبة بايثون القياسية فقط.
"""
import json
import time
import urllib.request
import urllib.error

BASE = "http://127.0.0.1:8080"
TIMEOUT_GET = 30     # ثانية
TIMEOUT_POST = 60    # ثانية (لقطة الشاشة قد تحتاج وقتاً أطول قليلاً)


def _get(path, timeout=TIMEOUT_GET):
    with urllib.request.urlopen(BASE + path, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def _post(path, payload, timeout=TIMEOUT_POST):
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        BASE + path,
        data=data,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def ping():
    """هل التطبيق والخادم جاهزان؟ يرجع مثل: {"ok":true,"service":true,"screen_capture":false}"""
    return _get("/ping", timeout=5)


def screen():
    """
    قراءة شجرة عناصر الشاشة الحالية كـ JSON:
    {"ok", "ui_tree", "active_package", "activity", "size", "nodes", "count"}
    بلا أي صورة — الصورة طلب منفصل تماماً.
    """
    return _get("/screen")


def screenshot(mask=True, timeout=25):
    """
    لقطة الشاشة (الخطوة 2) — JPEG مرمّزة base64 محجوبة الحقول الحساسة.
    حجب حقول كلمات المرور مفعّل افتراضياً — لا تُطلب صورة إلا بعد:
    فشل شجرة العناصر في تحديد الهدف، أو طلب المستخدم صراحة.
    يرجع: {"ok", "width", "height", "masked", "image_base64_jpeg", "source"}
    """
    try:
        return _get("/screenshot?mask=" + ("1" if mask else "0"), timeout=timeout)
    except urllib.error.HTTPError as e:
        return {"ok": False, "error": "خطأ HTTP من الخادم: {}".format(e.code)}
    except urllib.error.URLError as e:
        return {"ok": False, "error": "لا يوجد اتصال بالتطبيق: {}".format(e.reason)}


def screen_with_screenshot():
    """
    شجرة العناصر + لقطة الشاشة في طلب واحد (?screenshot=1) —
    يُستخدم فقط في الطبقات البصرية (د/هـ) بعد استنفاد خيارات الشجرة.
    الصورة تكون محجوبة الحساس من جهة التطبيق.
    """
    return _get("/screen?screenshot=1", timeout=30)


def apps():
    """قائمة التطبيقات المثبتة القابلة للفتح"""
    return _get("/apps")


def logs():
    """آخر سجلات العمليات من داخل التطبيق"""
    return _get("/logs")


def do(action, args=None, timeout=TIMEOUT_POST):
    """
    تنفيذ إجراء واحد على الهاتف.
    مثال: do("tap", {"x": 540, "y": 1200})
    يرجع مثل: {"ok": true, "detail": "..."} أو {"ok": false, "error": "..."}
    """
    payload = {"action": action, "args": args or {}}
    try:
        return _post("/action", payload, timeout=timeout)
    except urllib.error.HTTPError as e:
        return {"ok": False, "error": "خطأ HTTP من الخادم: {}".format(e.code)}
    except urllib.error.URLError as e:
        return {"ok": False, "error": "لا يوجد اتصال بالتطبيق: {}".format(e.reason)}


def wait_app(timeout_seconds=8):
    """انتظار جاهزية التطبيق والخادم (يُستخدم عند بدء الوكيل)"""
    for _ in range(int(timeout_seconds)):
        try:
            if ping().get("ok"):
                return True
        except Exception:
            pass
        time.sleep(1)
    return False
