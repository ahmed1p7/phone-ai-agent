# -*- coding: utf-8 -*-
"""
Eiko-Dive القسم 2 — منفذ الإجراءات (ACT):

ينفذ قرار النموذج {action, args, reason} على الهاتف عبر الجسر الموثوق
نفسه الذي يستخدمه إيكو (phone.do ← التطبيق 127.0.0.1:8080 برمز الإقران)،
مع نفس بوابة الأمان (security.check_action) لتأكيد الأفعال الخطرة.

قرار النموذج قد يستهدف العناصر بثلاث طرق — كلها تُحل هنا إلى هدف فعلي:
  - {"mark": 3}              → علامة #3 من Set-of-Marks (الأسلوب الأساسي)
  - {"label": "إرسال"}       → مطابقة نص عربية مبسطة
  - {"x": 540, "y": 1200}    → إحداثيات مباشرة
  - {"node": 17}             → معرف عنصر الشجرة (click_node الأصلي)

والأفعال المدعومة (مطابقة لأفعال التطبيق):
  tap, long_click, type, scroll, swipe, back, home, recents,
  open_app, find_and_click, click_node, wait, done
مرادفات شائعة من النماذج الصغيرة تُطبَّع تلقائياً (click→tap، إلخ).
"""
import time

import phone
import security

import screen_reader

# مرادفات قد يقولها نموذج صغير — تُطبَّع إلى فعل التطبيق
_ACTION_SYNONYMS = {
    "click": "tap",
    "press": "tap",
    "input": "type",
    "write": "type",
    "enter": "type",
    "text": "type",
    "scroll_down": "scroll",
    "scroll_up": "scroll",
    "swipe_down": "scroll",
    "open": "open_app",
    "launch": "open_app",
    "start": "open_app",
    "finish": "done",
    "stop": "done",
    "complete": "done",
    "answer": "done",
}

# أفعال عامة بلا وسائط — تمر مباشرة للتطبيق
_GLOBAL_ACTIONS = ("back", "home", "recents")


def normalize_action(action):
    """تطبيع اسم الفعل (مرادفات + فراغات + حالة أحرف)"""
    a = (action or "").strip().lower()
    return _ACTION_SYNONYMS.get(a, a)


def resolve_target(args, screen):
    """
    حل هدف الإجراء من args + الشاشة الحالية.
    يرجع ("xy", x, y) أو ("node", id) أو (None, None, None) إن لم يوجد.
    الصيغ المدعومة في args: mark / label / node / x+y.
    """
    args = args or {}
    marks = (screen or {}).get("marks") or []

    if args.get("mark") is not None:
        m = screen_reader.find_mark(marks, args.get("mark"))
        if m is None:
            return None, None, None
        if m.get("id"):
            return "node", m["id"], None
        return "xy", m.get("x"), m.get("y")

    if args.get("label"):
        m = screen_reader.mark_by_text(marks, args.get("label"))
        if m is None:
            return None, None, None
        if m.get("id"):
            return "node", m["id"], None
        return "xy", m.get("x"), m.get("y")

    if args.get("node"):
        return "node", args.get("node"), None

    if args.get("x") is not None and args.get("y") is not None:
        return "xy", int(args["x"]), int(args["y"])

    return None, None, None


def _gate(action, args):
    """
    بوابة الأمان نفسها المستخدمة في eiko._execute: deny→مرفوض،
    ask→تأكيد المستخدم (حوار Termux أو واجهة الصوت)، allow→متابعة.
    """
    decision, reason = security.check_action(
        action, args, active_package=phone.LAST_ACTIVE_PACKAGE)
    if decision == "deny":
        return False, "ممنوع أمنياً: " + str(reason)
    if decision == "ask":
        ok = security.confirm("الإجراء {} — {}".format(action, reason))
        if not ok:
            return False, "رفض المستخدم"
    return True, ""


def execute(decision, screen=None):
    """
    ACT — تنفيذ قرار واحد وإرجاع نتيجة التطبيق:
    {ok, action, detail/error, done?} — الإنهاء بـ action=done يرجع done=true.
    """
    if not isinstance(decision, dict):
        return {"ok": False, "error": "قرار غير صالح: {}".format(decision)}
    action = normalize_action(decision.get("action"))
    args = decision.get("args") or {}
    if not action:
        return {"ok": False, "error": "القرار بلا action"}

    if action == "done":
        summary = (args.get("summary") or decision.get("reason") or "تم").strip()
        return {"ok": True, "done": True, "summary": summary}

    if action in _GLOBAL_ACTIONS:
        allowed, why = _gate(action, {})
        if not allowed:
            return {"ok": False, "error": why}
        res = phone.do(action, {})
        res.setdefault("action", action)
        return res

    if action == "open_app":
        app = str(args.get("app") or args.get("package") or "").strip()
        if not app:
            return {"ok": False, "error": "open_app يحتاج app (اسم التطبيق)"}
        allowed, why = _gate("open_app", {"app": app})
        if not allowed:
            return {"ok": False, "error": why}
        res = phone.do("open_app", {"app": app})
        res.setdefault("action", "open_app")
        return res

    if action in ("tap", "long_click"):
        kind, a, b = resolve_target(args, screen)
        if kind == "node":
            verb = "click_node" if action == "tap" else "long_click"
            allowed, why = _gate(verb, {"node": a})
            if not allowed:
                return {"ok": False, "error": why}
            res = phone.do(verb, {"node": a})
        elif kind == "xy":
            allowed, why = _gate(action, {"x": a, "y": b})
            if not allowed:
                return {"ok": False, "error": why}
            res = phone.do(action, {"x": a, "y": b})
        else:
            return {"ok": False,
                    "error": "لم أجد الهدف — حدد mark أو label أو x,y في القرار"}
        res.setdefault("action", action)
        return res

    if action == "type":
        text = args.get("text")
        if text is None or str(text) == "":
            return {"ok": False, "error": "type يحتاج text"}
        # حقل محدد؟ انقر أولاً (actType يكتب في الحقل المفعّل)
        has_target = args.get("mark") is not None or args.get("label") or args.get("node")
        if has_target:
            tap_res = execute(
                {"action": "tap", "args": {k: args[k] for k in ("mark", "label", "node") if k in args}},
                screen)
            if not tap_res.get("ok"):
                return tap_res
        allowed, why = _gate("type", {"text": str(text)})
        if not allowed:
            return {"ok": False, "error": why}
        res = phone.do("type", {"text": str(text)})
        res.setdefault("action", "type")
        return res

    if action == "scroll":
        direction = str(args.get("direction") or "down").strip().lower()
        if direction not in ("up", "down", "left", "right"):
            return {"ok": False, "error": "direction يجب أن تكون up/down/left/right"}
        allowed, why = _gate("scroll", {"direction": direction})
        if not allowed:
            return {"ok": False, "error": why}
        res = phone.do("scroll", {"direction": direction})
        res.setdefault("action", "scroll")
        return res

    if action == "swipe":
        # اتجاه فقط → scroll؛ إحداثيات كاملة → swipe أربع نقاط
        if args.get("direction") and not args.get("x1"):
            return execute({"action": "scroll", "args": args}, screen)
        needed = ("x1", "y1", "x2", "y2")
        if not all(args.get(k) is not None for k in needed):
            return {"ok": False, "error": "swipe يحتاج direction أو x1,y1,x2,y2"}
        allowed, why = _gate("swipe", dict(args))
        if not allowed:
            return {"ok": False, "error": why}
        res = phone.do("swipe", {k: int(args[k]) for k in needed})
        res.setdefault("action", "swipe")
        return res

    if action == "find_and_click":
        text = str(args.get("text") or "").strip()
        if not text:
            return {"ok": False, "error": "find_and_click يحتاج text"}
        allowed, why = _gate("find_and_click", {"text": text})
        if not allowed:
            return {"ok": False, "error": why}
        res = phone.do("find_and_click", {"text": text})
        res.setdefault("action", "find_and_click")
        return res

    if action == "click_node":
        node = args.get("node")
        if node is None:
            return {"ok": False, "error": "click_node يحتاج node"}
        allowed, why = _gate("click_node", {"node": node})
        if not allowed:
            return {"ok": False, "error": why}
        res = phone.do("click_node", {"node": int(node)})
        res.setdefault("action", "click_node")
        return res

    if action == "wait":
        try:
            seconds = min(float(args.get("seconds") or 1.0), 10.0)
        except (TypeError, ValueError):
            seconds = 1.0
        time.sleep(seconds)
        return {"ok": True, "action": "wait", "detail": "انتظر {} ثانية".format(seconds)}

    return {"ok": False,
            "error": "فعل غير معروف: {} — الأفعال: tap/type/scroll/swipe/long_click/"
                     "open_app/back/home/recents/find_and_click/click_node/wait/done".format(action)}
