# -*- coding: utf-8 -*-
"""
Eiko-Dive القسم 2 — قارئ الشاشة (SEE):

يجلب شجرة عناصر الشاشة من تطبيق إيكو (127.0.0.1:8080 — GET /screen برمز
الإقران عبر phone.py) ويحوّلها إلى ما يقرؤه النموذج المحلي:

  - marks:  عناصر قابلة للتفاعل مرقمة (#1، #2، …) — Set-of-Marks
  - som_lines: أسطر نصية مضغوطة «#3 button \"إرسال\" (540, 1200)»
  - signature: بصمة الشاشة (تتغير عند أي تغيّر معنوي) — لـ settle_detector
  - keyboard: هل لوحة المفاتيح مفتوحة

التوافق دائم في الاتجاهين:
  - تطبيق إصدار Eiko-Dive يرسل som/signature/keyboard جاهزة في JSON → تُستخدم كما هي.
  - تطبيق أقدم (بلا هذه الحقول) → تُبنى العلامات والبصمة هنا من ui_tree نفسها.

بلا إنترنت إطلاقاً: JSON من التطبيق عبر loopback فقط.
"""
import hashlib
import json
import os

import phone
from matcher.normalize import normalize

# سقف عدد العلامات في القائمة المرسلة للنموذج (افتراضي القسم 1)
DEFAULT_SOM_BUDGET = 40


def _dive_cfg():
    """قراءة قسم dive من config.json (بجانب هذا الملف) — قاموس فارغ عند الفشل"""
    here = os.path.dirname(os.path.abspath(__file__))
    try:
        with open(os.path.join(here, "config.json"), "r", encoding="utf-8") as f:
            cfg = json.load(f)
    except Exception:
        return {}
    d = cfg.get("dive")
    return d if isinstance(d, dict) else {}


def _som_budget():
    try:
        return int(_dive_cfg().get("som_budget") or DEFAULT_SOM_BUDGET)
    except Exception:
        return DEFAULT_SOM_BUDGET


def capture():
    """
    SEE — قراءة الشاشة مرة واحدة وإرجاع الصورة الدلالية الكاملة:
    {ok, app, app_label, activity, size, keyboard, signature, marks, som_lines, raw}
    """
    scr = phone.screen()
    if not scr.get("ok"):
        return {"ok": False, "error": scr.get("error", "تعذر قراءة الشاشة"), "raw": scr}

    som = scr.get("som")
    if isinstance(som, list) and som:
        marks = [_normalize_mark(m) for m in som if isinstance(m, dict)]
    else:
        marks = _marks_from_tree(scr)

    budget = _som_budget()
    marks = marks[:budget]
    # إعادة الترقيم بعد القص حتى تبقى الأرقام متتالية 1..N
    for i, m in enumerate(marks):
        m["n"] = i + 1

    signature = scr.get("signature") or _signature_fallback(scr, marks)

    return {
        "ok": True,
        "app": scr.get("active_package") or scr.get("app") or "",
        "app_label": scr.get("app_label") or "",
        "activity": scr.get("activity") or "",
        "size": scr.get("size") or [],
        "keyboard": bool(scr.get("keyboard")),
        "signature": signature,
        "marks": marks,
        "som_lines": [render_line(m) for m in marks],
        "raw": scr,
    }


# ================= بناء العلامات =================

def _normalize_mark(m):
    """علامة واحدة من تطبيق Eiko-Dive: {n, id, role, label, value, x, y, flags}"""
    flags = m.get("flags")
    if not isinstance(flags, list):
        flags = []
    return {
        "n": int(m.get("n") or 0),
        "id": int(m.get("id") or 0),
        "role": str(m.get("role") or "button"),
        "label": str(m.get("label") or "")[:80],
        "value": str(m.get("value") or "")[:60],
        "x": int(m.get("x") or 0),
        "y": int(m.get("y") or 0),
        "flags": [str(f) for f in flags],
    }


def _marks_from_tree(scr):
    """
    احتياط التوافق: بناء العلامات من ui_tree (تطبيق قديم بلا حقل som).
    ui_tree يكتب: id, text, desc, res, c[x,y], clickable, editable, scrollable, password.
    """
    marks = []
    tree = scr.get("ui_tree")
    if not isinstance(tree, list):
        return marks
    for entry in tree:
        if not isinstance(entry, dict):
            continue
        clickable = bool(entry.get("clickable"))
        editable = bool(entry.get("editable"))
        scrollable = bool(entry.get("scrollable"))
        password = bool(entry.get("password"))
        if not (clickable or editable or scrollable):
            continue
        label = entry.get("text") or entry.get("desc") or ""
        c = entry.get("c") or [0, 0]
        if editable:
            role = "field"
        elif scrollable:
            role = "list"
        else:
            role = "button"
        flags = []
        if scrollable:
            flags.append("scrollable")
        if password:
            flags.append("password")
        marks.append({
            "n": len(marks) + 1,
            "id": int(entry.get("id") or 0),
            "role": role,
            "label": str(label)[:80],
            "value": "" if password else str(entry.get("text") or "")[:60],
            "x": int(c[0] or 0),
            "y": int(c[1] or 0),
            "flags": flags,
        })
    return marks


def render_line(mark):
    """سطر علامة واحد مضغوط: #3 button \"إرسال\" (540, 1200) [disabled]"""
    flags = mark.get("flags") or []
    line = "#{} {} {}({}, {})".format(
        mark.get("n"),
        mark.get("role"),
        '"{}" '.format((mark.get("label") or "").replace('"', "'"))
        if mark.get("label") else "",
        mark.get("x") or 0,
        mark.get("y") or 0,
    )
    for f in flags:
        line += " [{}]".format(f)
    return line.rstrip()


def find_mark(marks, n):
    """إيجاد علامة برقمها #n — أو None"""
    try:
        n = int(n)
    except (TypeError, ValueError):
        return None
    for m in marks:
        if int(m.get("n") or 0) == n:
            return m
    return None


def mark_by_text(marks, text):
    """إيجاد أول علامة يطابق نصها (تطبيع عربي) النص المطلوب — أو None"""
    if not text:
        return None
    q = normalize(str(text))
    for m in marks:
        label = normalize(m.get("label") or "")
        if label and (q in label or label in q):
            return m
    return None


# ================= بصمة الشاشة (احتياط التوافق) =================

def _signature_fallback(scr, marks):
    """
    بصمة SHA-256 عندما لا يرسلها التطبيق: من الحزمة + لوحة المفاتيح
    + خصائص العلامات (الدور/النص/القيمة/الموضع/الأعلام).
    """
    parts = [
        str(scr.get("active_package") or scr.get("app") or ""),
        "kb" if scr.get("keyboard") else "-",
    ]
    for m in marks:
        parts.append("{id}:{role}:{label}={value}@{x},{y};{flags}".format(
            id=m.get("id"), role=m.get("role"), label=m.get("label"),
            value=m.get("value"), x=m.get("x"), y=m.get("y"),
            flags=",".join(m.get("flags") or []),
        ))
    blob = "|".join(parts)
    return hashlib.sha256(blob.encode("utf-8")).hexdigest()
