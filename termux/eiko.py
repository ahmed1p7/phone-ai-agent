# -*- coding: utf-8 -*-
"""
إيكو — الوكيل الرئيسي (Termux).

سلّم السرعة الإلزامي — أولوية تنفيذ أي أمر:
  (أ) مطابقة مهمة محفوظة  → تنفيذ فوري (< 50ms)
  (ب) شجرة العناصر + بحث نصي → تنفيذ فوري (50-200ms)
  (ج) نموذج نصي صغير محلي (Qwen2.5-1.5B عبر llama.cpp) → 1-2s
  (د) رؤية سحابية (Gemini Flash) → فقط إذا لزم (مطفأة افتراضياً — cloud_vision)
  (هـ) رؤية محلية (Qwen2-VL-2B) → فقط بدون إنترنت

قواعد الصورة (قاعدة السرعة رقم 1 و 3): شجرة العناصر هي المصدر الأساسي —
لا لقطة شاشة إلا إذا فشلت الشجرة أو طلبها المستخدم صراحة، وقبل إرسال أي
صورة لطبقة بصرية تُحجب حقول كلمات المرور (من جهة التطبيق) ويُسجَّل سبب
استخدامها في logs/performance.log.

كل مهمة تُسجَّل بطبقتها وزمنها (performance.py) والتقرير الأسبوعي:
  python eiko.py --report

أمثلة تشغيل:
  python eiko.py "افتح إنستغرام"
  python eiko.py --connect          # الميزة 1 — الإقران من .env ثم تحقق فوري «✅ إيكو جاهز»
  python eiko.py "اتصل على 06xxxxxxxx"   # الميزة 2 — رابط عميق محلي (اتصال/واتساب/رسائل)
  python eiko.py "اضغط تسجيل الدخول" --verbose
  python eiko.py --listen            # وضع الاستماع: «يا إيكو افتح واتساب»
  python eiko.py --interactive        # محادثة نصية سطر بسطر
  python eiko.py --stats              # إحصائيات الذاكرة
  python eiko.py --layers             # حالة الطبقات الخمس
  python eiko.py --report             # تقرير الأداء الأسبوعي
  python eiko.py --asr-status         # (M1) حالة محركات التعرف الصوتي
  python eiko.py --stt-probe          # (M1) اكتشاف دعم -l في termux-speech-to-text
  python eiko.py --asr-test           # (M1) قياس محركات الصوت على أوامرك
  python eiko.py --daemon-start       # (M2) الوكيل الدائم: قفل إيقاظ + إشعار + إعادة تشغيل
  python eiko.py --daemon-status      # (M2) حالة الوكيل الدائم
  python eiko.py --daemon-stop        # (M2) إيقاف الوكيل الدائم
  python eiko.py --wake-test          # (M3) فحص خدمة كلمة التنبيه في التطبيق
  python eiko.py --wake-calibrate     # (M3) معايرة حد السكون لأرضية ضجيجك
  python train.py demo "اسم_المهمة"   # تعليم مهمة جديدة (وضع العرض)
"""
import argparse
import base64
import json
import os
import signal
import subprocess
import sys
import time

import asr
import brain
import cancel as cancel_mod
import context as context_mod
import daemon
import executor
import app_registry
import helpers
import learning
import local_models
import pattern_detector
import performance
import phone
import planner
import secrets_store
import security
import voice
import whatsapp
import paths


# ================= أدوات مساعدة =================

def parse_env(text):
    """
    الميزة 1 — قراءة ملف .env بسيط (KEY=VALUE) — دالة نقية للأسطر:
    تتجاهل التعليقات والأسطر الفارغة وتنزع علامات الاقتباس الحافة.
    المفاتيح المتوقعة: EIKO_TOKEN (وEIKO_HOST/EIKO_PORT اختيارياً للمستقبل).
    """
    out = {}
    for line in (text or "").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, value = line.partition("=")
        value = value.strip().strip('"').strip("'")
        if key.strip():
            out[key.strip()] = value
    return out


def connect_from_env(env_path=None):
    """
    الميزة 1 — الإقران من .env: يقرأ EIKO_TOKEN ويخزنه في ملف الأسرار ثم
    يتحقق فورياً من قبول التطبيق له. نجاح = «✅ إيكو جاهز».
    يرجع True عند الإقران المكتمل.
    """
    here = os.path.dirname(os.path.abspath(__file__))
    path = env_path or os.path.join(here, ".env")
    try:
        with open(path, "r", encoding="utf-8") as f:
            env = parse_env(f.read())
    except FileNotFoundError:
        print("لا يوجد ملف .env — انسخ أمر التثبيت الكامل من تطبيق إيكو (زر النسخ)")
        print("  أو يدوياً: echo \"EIKO_TOKEN=<الرمز>\" > .env")
        return False
    token = env.get("EIKO_TOKEN", "").strip()
    if not token:
        print("ملف .env موجود لكن EIKO_TOKEN فارغ — انسخ الأمر الكامل من شاشة إقران إيكو.")
        return False
    secrets_store.set_key("control_token", token)
    print("حُفظ رمز الإقران من .env في: " + secrets_store.path())
    res = phone.ping()
    if res.get("ok"):
        print("✅ إيكو جاهز — التطبيق يقبل الرمز والخادم يعمل على 127.0.0.1:8080")
        print("جرّب الآن: python eiko.py \"افتح الكاميرا\"")
        return True
    if res.get("auth_required"):
        print("✗ التطبيق يرفض الرمز — أعد نسخ أمر التثبيت من شاشة إيكو (يُولد رمز جديد بإعادة التثبيت/مسح البيانات)")
    else:
        print("✗ الرمز مخزن لكن تطبيق إيكو غير متصل: فعّل خدمة التحكم من التطبيق ثم أعد --connect")
    return False


def _wait_phone_ready():
    """التأكد أن تطبيق إيكو والخادم متصلان قبل البدء"""
    if phone.wait_app(8):
        return True
    print("تطبيق «إيكو» غير متصل. تحقق من:")
    print("  1) تفعيل الخدمة: الإعدادات ← إمكانية الوصول ← الخدمات المثبتة ← إيكو ← تشغيل")
    print("  2) فتح تطبيق «إيكو» والتأكد أن الحالة: الخدمة تعمل")
    return False


def _apps_line():
    """سطر مختصر بقائمة التطبيقات يساعد النماذج في open_app"""
    try:
        res = phone.apps()
        if res.get("ok"):
            pairs = [
                "{}={}".format(a.get("app", ""), a.get("package", ""))
                for a in res.get("apps", [])[:80]
            ]
            return "قائمة التطبيقات المتاحة (الاسم=الحزمة): " + "؛ ".join(pairs)
    except Exception:
        pass
    return ""


def _execute(action, args, confirm_fn=None):
    """تنفيذ إجراء واحد بعد فحصه أمنياً (تأكيد/رفض عند الخطورة)"""
    # M4 — نمرر التطبيق النشط حتى تُمنع اللقطات/الكتابة داخل التطبيقات المحروسة
    decision, reason = security.check_action(
        action, args, active_package=phone.LAST_ACTIVE_PACKAGE)
    if decision == "deny":
        print("   مرفوض أمنياً: " + reason)
        return {"ok": False, "error": "ممنوع: " + reason}
    if decision == "ask":
        if confirm_fn is not None:
            ok = confirm_fn("الإجراء {} — {}".format(action, reason))
        else:
            ok = security.confirm("الإجراء {} — {}".format(action, reason))
        if not ok:
            print("   رفض المستخدم الإجراء.")
            return {"ok": False, "error": "رفض المستخدم"}
    res = phone.do(action, args)
    # M4 — تتبع آخر استخدام للتطبيق المفتوح (ترتيب مطابقة أفضل)
    if res.get("ok") and action == "open_app":
        try:
            app_registry.update_last_used(
                str(args.get("app", args.get("package", "")) or ""))
        except Exception:
            pass
    return res


def _capture_masked():
    """
    التقاط لقطة محجوبة الحساس + سبب الاستخدام (قاعدة السرعة رقم 3).
    تُستدعى فقط من الطبقات البصرية (د/هـ) بعد استنفاد خيارات الشجرة،
    أو عندما يطلب النموذج/المستخدم صراحة إجراء screenshot.
    """
    res = phone.screenshot(mask=True)
    if res.get("ok") and res.get("image_base64_jpeg"):
        b64 = res["image_base64_jpeg"]
        path = None
        try:
            paths.ensure_dirs()
            path = os.path.join(paths.SCREENS_DIR, "last.jpg")
            with open(path, "wb") as f:
                f.write(base64.b64decode(b64))
        except Exception:
            path = None
        return b64, path
    return None, None


def _screen_and_record():
    """M4 — قراءة الشاشة وتسجيل قدرات التطبيق الحالي (مرة لكل تغيّر)"""
    scr = phone.screen()
    try:
        app_registry.record_capabilities(phone.LAST_ACTIVE_PACKAGE, scr)
    except Exception:
        pass
    return scr


def _screen_texts(screen):
    """M7A — مجموعة نصوص الشاشة (للتحقق من تغيّرها بعد كل خطوة)"""
    from matcher import normalize
    texts = set()
    for node in (screen or {}).get("ui_tree", []) or (screen or {}).get("nodes", []):
        for key in ("text", "desc"):
            t = node.get(key)
            if t:
                texts.add(normalize(str(t)))
    return texts


def _screen_context_answer(ctx):
    """
    الميزة 4 — جواب عربي منطوق لسؤال «شنو على الشاشة؟» — دالة نقية.
    يذكر التطبيق الحالي، الأزرار القابلة للنقر، حقول الكتابة، والنصوص الظاهرة.
    """
    if not (ctx or {}).get("ok"):
        return "تعذر قراءة الشاشة الآن."
    app = ctx.get("app_label") or ctx.get("app") or "غير معروف"
    parts = ["أنت الآن في {}".format(app)]
    if ctx.get("clickable"):
        parts.append("أزرار يمكنك الضغط عليها: " + "، ".join(ctx["clickable"][:8]))
    if ctx.get("writable"):
        parts.append("حقول كتابة: " + "، ".join(ctx["writable"][:5]))
    if ctx.get("visible_text"):
        shown = ctx["visible_text"][:10]
        extra = "" if len(ctx["visible_text"]) <= 10 else "، و{} نصاً آخر".format(
            len(ctx["visible_text"]) - 10)
        parts.append("نصوص ظاهرة: " + "، ".join(shown) + extra)
    if not ctx.get("clickable") and not ctx.get("visible_text"):
        parts.append("لا نصوص مقروءة — ربما صورة أو لعبة تحتاج الرؤية.")
    return ". ".join(parts)


def get_screen_context():
    """
    الميزة 4 — سياق الشاشة الكامل: التطبيق الحالي (الحزمة والاسم الظاهر)
    + كل عنصر قابل للنقر/الكتابة + النصوص الظاهرة — من شجرة العناصر فقط
    (قاعدة السرعة رقم 1: بلا أي لقطة صورة).
    """
    scr = phone.screen()
    if not scr.get("ok"):
        return {"ok": False, "error": scr.get("error", "تعذر قراءة الشاشة")}
    tree = scr.get("ui_tree") or scr.get("nodes") or []
    clickable, writable, texts = [], [], []
    for node in tree:
        label = str(node.get("text") or node.get("desc") or "").strip()
        if node.get("editable"):
            writable.append(label or str(node.get("res") or "حقل كتابة"))
        elif node.get("clickable") and label:
            clickable.append(label)
        if label and label not in texts:
            texts.append(label)
    return {
        "ok": True,
        "app": scr.get("active_package") or scr.get("app") or "",
        "app_label": scr.get("app_label") or "",
        "activity": scr.get("activity", ""),
        "clickable": clickable[:20],
        "writable": writable[:10],
        "visible_text": texts[:24],
        "count": scr.get("count", 0),
    }


def _layer_status():
    """حالة جاهزية الطبقات الخمس — تعرض بـ: python eiko.py --layers"""
    learning.init()
    try:
        with learning._conn() as c:
            n_tasks = c.execute("SELECT COUNT(*) FROM tasks WHERE success=1").fetchone()[0]
    except Exception:
        n_tasks = 0
    text_ok, text_why = local_models.available("text")
    vision_ok, vision_why = local_models.available("vision")
    cloud_flag = bool(security.CONFIG.get("cloud_vision", False))
    cloud_key = bool(os.environ.get("GEMINI_API_KEY", ""))
    try:
        tree_ok = phone.ping().get("ok", False)
        tree_why = "" if tree_ok else "تطبيق إيكو غير متصل"
    except Exception:
        tree_ok, tree_why = False, "تطبيق إيكو غير متصل"
    return [
        ("أ", "مهمة محفوظة", True, "{} مهمة ناجحة محفوظة".format(n_tasks)),
        ("ب", "شجرة العناصر + بحث نصي", tree_ok, tree_why),
        ("ج", "نصي محلي Qwen2.5-1.5B", text_ok, text_why),
        ("د", "رؤية سحابية Gemini", cloud_flag and cloud_key,
         "" if cloud_flag and cloud_key else
         "مطفأة افتراضياً (cloud_vision في config.json" +
         (" + مفتاح GEMINI_API_KEY" if cloud_flag else "") + ")"),
        ("هـ", "رؤية محلية Qwen2-VL-2B", vision_ok, vision_why),
    ]


# ================= حلقة الطبقات النموذجية (ج/د/هـ) =================
