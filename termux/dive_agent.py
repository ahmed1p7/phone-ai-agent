# -*- coding: utf-8 -*-
"""
Eiko-Dive القسم 2 — حلقة see → think → act (القلب):

    لكل خطوة (حتى max_steps):
        1. SEE    — screen_reader.capture(): شاشة مرقّمة Set-of-Marks + بصمة
        2. THINK  — local_model.decide(): قرار JSON من llama.cpp المحلي
        3. ACT    — action_executor.execute(): تنفيذ عبر التطبيق (127.0.0.1)
        4. SETTLE — settle_detector.wait_for_settle(): انتظار استقرار الشاشة
                    (بصمة لم تتغير 300ms) بدل sleep ثابت — عند توفره،
                    وإلا تأخير قصير محافظ
        5. كسر الحلقة: (بصمة الشاشة + الفعل) المكرر يُرفض ويُنبَّه النموذج،
           وعدّاد stuck يرتفع إذا لم تتغير الشاشة (أسلوب PhoneDive نفسه)

التكامل مع إيكو القائم (القسم 6 من المواصفة):
    - التنفيذ عبر phone.do (نفس الجسر) وبوابة security.check_action نفسها
    - كل خطوة تُسجل في learning.observe_task (ذاكرة عرضية لكل خطوة)
    - apps_aliases من config تُمرر كتلميح تطبيقات للنموذج

تشغيل مباشر:
    python dive_agent.py "افتح الإعدادات وفعّل الوضع الداكن"
    python dive_agent.py "..." --steps 30 --verbose
"""
import argparse
import json
import os
import sys
import time

import phone
import screen_reader
import action_executor
import local_model

# settle_detector اختياري عند التنفيذ لكنه دائماً موجود مع القسم 4
try:
    import settle_detector
except ImportError:
    settle_detector = None

# سجل تنفيذي بسيط لكل مهمة (يُكتب في data_dir/logs)
LOGS_DIR = os.path.join(os.environ.get("EIKO_DATA_DIR") or "/sdcard/Eiko", "logs")


def _dive_cfg():
    try:
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)),
                               "config.json"), "r", encoding="utf-8") as f:
            return (json.load(f).get("dive") or {})
    except Exception:
        return {}


def _max_steps_default():
    try:
        return int(_dive_cfg().get("max_steps") or 30)
    except Exception:
        return 30


def _apps_hint():
    """سطر تطبيقات مختصر (على غرار eiko._apps_line) لتلميح open_app للنموذج"""
    try:
        res = phone.apps()
        if res.get("ok"):
            pairs = [u"{}={}".format(a.get("app", ""), a.get("package", ""))
                     for a in res.get("apps", [])[:40]]
            return u"تطبيقات متاحة (الاسم=الحزمة): " + u"؛ ".join(pairs)
    except Exception:
        pass
    return ""


def _action_key(decision):
    """مفتاح فعل مختصر لكسر الحلقة: الفعل + الهدف الأساسي"""
    args = decision.get("args") or {}
    target = args.get("mark") or args.get("label") or args.get("node") or \
        (args.get("x"), args.get("y")) or args.get("app") or \
        args.get("direction") or args.get("text")
    return u"{}|{}".format(decision.get("action"), str(target))


def run_task(task, max_steps=None, verbose=False, think_fn=None, capture_fn=None,
             speak_summary=False):
    """
    الحلقة الكاملة لمهمة واحدة. يرجع:
    {"ok": bool, "success": bool, "steps": n, "summary": str, "history": [...]}

    think_fn/capture_fn قابلة للحقن للاختبار الآلي (بدون هاتف ولا نموذج).
    """
    task = (task or "").strip()
    if not task:
        return {"ok": False, "success": False, "steps": 0,
                "summary": u"لا يوجد طلب", "history": []}
    max_steps = max_steps or _max_steps_default()
    capture_fn = capture_fn or screen_reader.capture
    think_fn = think_fn or (lambda t, scr, hist, stuck, notes:
                            local_model.decide(t, scr, hist, stuck, notes))

    # 0. جاهزية التطبيق (اليد والعين) — رسالة إرشاد عند غيابه
    if not phone.wait_app(8):
        return {"ok": False, "success": False, "steps": 0,
                "summary": u"تطبيق إيكو غير متصل — فعّل خدمة التحكم من التطبيق",
                "history": []}

    apps_hint = _apps_hint()
    history = []          # سجل الخطوات (قرار + نتيجة)
    history_lines = []    # أسطر مضغوطة للنموذج
    attempted = set()     # كاسر الحلقة: (بصمة الشاشة، مفتاح الفعل)
    stuck = 0
    last_signature = None
    task_id = u"dive-" + str(int(time.time()))
    verbose and print(u"المهمة: " + task + u" — سقف الخطوات: {}".format(max_steps))

    for step in range(1, max_steps + 1):
        # ============ 1. SEE ============
        screen = capture_fn()
        if not screen.get("ok"):
            summary = u"تعذر قراءة الشاشة: " + str(screen.get("error"))
            _observe(task_id, False, history)
            return {"ok": False, "success": False, "steps": step - 1,
                    "summary": summary, "history": history}

        # ============ 2. THINK ============
        notes = []
        if apps_hint and step == 1:
            notes.append(apps_hint)
        try:
            decision = think_fn(task, screen, history_lines, stuck, notes)
        except Exception as e:
            _observe(task_id, False, history)
            return {"ok": False, "success": False, "steps": step - 1,
                    "summary": u"النموذج المحلي: {}".format(e), "history": history}

        action = action_executor.normalize_action(decision.get("action"))
        key = _action_key(decision)
        sig = screen.get("signature")

        # كاسر الحلقة: نفس الفعل على نفس الشاشة سبق تجربته → إجبار التغيير
        if (sig, key) in attempted:
            notes.append(u"هذا الفعل نفسه جُرّب على هذه الشاشة — اختر أسلوباً مختلفاً الآن.")
            decision = think_fn(task, screen, history_lines, stuck, notes)
            action = action_executor.normalize_action(decision.get("action"))
            key = _action_key(decision)
            if (sig, key) in attempted:
                _observe(task_id, False, history)
                return {"ok": True, "success": False, "steps": step,
                        "summary": u"حلقة مكررة: نفس الفعل على نفس الشاشة ({})".format(
                            decision.get("action")),
                        "history": history}
        attempted.add((sig, key))

        verbose and print(u"[{}] قرار: {} {} — {}".format(
            step, action, json.dumps(decision.get("args") or {}, ensure_ascii=False),
            decision.get("reason") or ""))

        # ============ 3. ACT ============
        result = action_executor.execute(decision, screen)
        history.append({
            "step": step,
            "screen_signature": sig,
            "decision": decision,
            "result": {k: result.get(k) for k in ("ok", "detail", "error", "done")},
            "screen_summary": local_model.screen_summary(screen),
        })
        history_lines.append(u"{} {} → {}".format(
            action, decision.get("args") or {}, u"نجح" if result.get("ok") else u"فشل"))

        # إنهاء بنجاح؟ (done أو فعل معلَن الاكتمال)
        if result.get("done") or action == "done":
            summary = result.get("summary") or decision.get("reason") or u"تم"
            _observe(task_id, True, history)
            if speak_summary:
                _speak(summary)
            return {"ok": True, "success": True, "steps": step,
                    "summary": summary, "history": history}

        # ============ 4. SETTLE ============
        settled = None
        if settle_detector is not None:
            try:
                settle_info = settle_detector.wait_for_settle(
                    from_signature=sig,
                    timeout_ms=_settle_timeout_ms())
                settled = settle_info.get("settled")
            except Exception:
                settled = None
        if settled is None:
            time.sleep(_fallback_delay_s())

        # ============ 5. stuck — الشاشة لم تتغير؟ ============
        new_sig = None
        try:
            after = capture_fn()
            new_sig = after.get("signature")
        except Exception:
            pass
        stuck = stuck + 1 if (new_sig is not None and new_sig == sig) else 0
        last_signature = new_sig or sig

    # استنفد الخطوات
    summary = u"وصلت سقف الخطوات ({}). آخر شاشة: {}".format(
        max_steps, local_model.screen_summary(screen))
    _observe(task_id, False, history)
    if speak_summary:
        _speak(summary)
    return {"ok": True, "success": False, "steps": max_steps,
            "summary": summary, "history": history, "last_signature": last_signature}


# ================= تكاملات صغيرة =================

def _settle_timeout_ms():
    try:
        return int(_dive_cfg().get("settle_timeout_ms") or 3000)
    except Exception:
        return 3000


def _fallback_delay_s():
    """تأخير احتياطي حين settle_detector غير متاح (إصدار مبكر)"""
    try:
        return float(_dive_cfg().get("fallback_delay_s") or 0.8)
    except Exception:
        return 0.8


def _observe(task_id, ok, history):
    """تسجيل الحلقة في ذاكرة التعلم (أفضل جهد — لا يفشل المهمة أبداً)"""
    try:
        import learning
        learning.observe_task(task_id, ok, executed=[
            h.get("decision", {}).get("action", "") for h in (history or [])
        ])
    except Exception:
        pass


def _speak(text):
    """نطق الملخص عبر محرك الهاتف (نفس صوت إيكو) — أفضل جهد"""
    try:
        import voice
        voice.speak(text)
    except Exception:
        pass


def write_log(task, result):
    """كتابة سجل JSON للمهمة في logs/ (تقييم لاحق) — أفضل جهد"""
    try:
        os.makedirs(LOGS_DIR, exist_ok=True)
        path = os.path.join(LOGS_DIR, "dive.log")
        entry = {
            "ts": time.strftime("%Y-%m-%d %H:%M:%S"),
            "task": task,
            "success": bool(result.get("success")),
            "steps": result.get("steps"),
            "summary": result.get("summary"),
        }
        with open(path, "a", encoding="utf-8") as f:
            f.write(json.dumps(entry, ensure_ascii=False) + "\n")
    except Exception:
        pass


def main():
    parser = argparse.ArgumentParser(
        description=u"إيكو دايف — حلقة see→think→act محلية بالكامل")
    parser.add_argument("task", nargs="?", help=u"المهمة نصاً مثل: افتح الكاميرا")
    parser.add_argument("--steps", type=int, default=None,
                        help=u"سقف الخطوات (افتراضياً 30)")
    parser.add_argument("--verbose", "-v", action="store_true",
                        help=u"عرض كل قرار ونتيجة")
    parser.add_argument("--speak", action="store_true",
                        help=u"نطق الملخص النهائي عبر محرك الهاتف")
    args = parser.parse_args()
    if not args.task:
        parser.print_help()
        sys.exit(2)

    result = run_task(args.task, max_steps=args.steps,
                      verbose=args.verbose, speak_summary=args.speak)
    print((u"✓ " if result.get("success") else u"✗ ") +
          result.get("summary", u""))
    write_log(args.task, result)
    sys.exit(0 if result.get("success") else 1)


if __name__ == "__main__":
    main()
