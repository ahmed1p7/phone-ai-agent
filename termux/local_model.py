# -*- coding: utf-8 -*-
"""
Eiko-Dive القسم 2/3 — النموذج المحلي (THINK):

غلاف مضمون المحلية 100% حول خادم llama.cpp في 127.0.0.1 (المنفذ من
config: llama_port_text) — نفس الخادم الذي يشغّل إيكو منذ البداية
(نموذج GGUF محلي، لا API ولا مفاتيح ولا إنترنت).

الفرق عن local_models.think_local العام: برومبت مخصص لوكيل الشاشة
(Set-of-Marks مضغوطة بدل JSON الشجرة الكاملة) — فسياق صغير يتناسب مع
نموذج 1.5B-2B على A54، وبصمة قرار JSON صارمة.

كل نداء يمر حصراً عبر local_models._chat إلى 127.0.0.1 — لو انقطع
الخادم يضمنه local_models.ensure_server (نفس سلوك إيكو الأصلي).
"""
import json
import re

import local_models

# ================= برومبت النظام — عقد الإخراج الصارم =================

DIVE_SYSTEM = """أنت «إيكو دايف»: وكيل يتحكم بهاتف أندرويد عبر شاشة مرقّمة (Set-of-Marks).
مهمتك: تنفيذ طلب المستخدم خطوة خطوة — انظر للشاشة، اختر فعلاً واحداً في كل رد.

الأفعال المتاحة حصراً:
- tap: انقر عنصراً — الهدف بـ {"mark": N} (الأساسي) أو {"label": "نص"} أو {"x":..,"y":..}
- type: اكتب نصاً في حقل — {"mark": N} أو {"label":...} للحقل + {"text": "المحتوى"}
- scroll: مرّر — {"direction": "down"|"up"|"left"|"right"}
- swipe: سحب بإحداثيات — {"x1":..,"y1":..,"x2":..,"y2":..}
- open_app: افتح تطبيقاً — {"app": "الاسم"}
- back | home | recents: زر النظام بلا وسائط
- find_and_click: ابحث عن نص وانقره — {"text": "..."}
- wait: انتظر — {"seconds": 1}
- done: المهمة انتهت — {"summary": "ملخص قصير بالعربية"}

قواعد إلزامية:
1. ردك JSON واحد فقط بهذا الشكل، بلا أي كلام قبله أو بعده:
   {"action": "...", "args": {...}, "reason": "سبب قصير بالعربية"}
2. استهدف العناصر برقمها #N من قائمة العناصر المرسلة — لا تخترع أرقاماً.
3. اكتب بالحقل العربي مباشرة (type يدعم العربية).
4. إن لم تجد ما يناسب في الشاشة الحالية: مرّر (scroll) أو افتح تطبيقاً آخر.
5. إن كان الطلب سؤالاً عن محتوى الشاشة، أجب بـ done وsummary يحوي الجواب.
"""


def build_user_prompt(task, screen, history_lines=(), stuck=0, notes=()):
    """
    بناء سطر المستخدم — نفس ترتيب PhoneDive (ذاكرة ثابتة أولاً للذاكرة
    المؤقتة للخادم، ثم الحالة الديناميكية) بأحجام مضغوطة للنموذج الصغير.
    """
    parts = []
    parts.append(u"التطبيق: {}{}".format(
        screen.get("app_label") or screen.get("app") or "",
        u" (لوحة المفاتيح مفتوحة)" if screen.get("keyboard") else u"",
    ))
    som = screen.get("som_lines") or []
    if som:
        parts.append(u"عناصر الشاشة (#رقم دور \"نص\" (x,y) [حالة]):")
        parts.extend(som)
    else:
        parts.append(u"(لا عناصر قابلة للترقيم الآن — استخدم scroll أو open_app أو أجب done)")
    parts.append(u"")
    parts.append(u"الطلب: " + str(task))
    if history_lines:
        parts.append(u"خطواتك السابقة (الأقدم أولاً):")
        parts.extend(u"- " + str(h) for h in list(history_lines)[-12:])
    if stuck > 0:
        parts.append(u"تنبيه: الشاشة لم تتغير بعد آخر إجراء — جرّب أسلوباً آخر أو scroll.")
    for note in notes:
        parts.append(u"ملاحظة: " + str(note))
    parts.append(u"")
    parts.append(u"أخرج JSON القرار التالي الآن:")
    return "\n".join(parts)


# ================= استدعاء النموذج المحلي =================

def decide(task, screen, history_lines=(), stuck=0, notes=()):
    """
    THINK — القرار التالي من النموذج المحلي.
    يضمن خادم llama ثم برومبت واحد ويعيد قرار dict: {action, args, reason}.
    يرفع RuntimeError عند غياب الخادم أو رد غير قابل للتحليل.
    """
    ok, reason = local_models.ensure_server("text")
    if not ok:
        raise RuntimeError(u"النموذج المحلي غير متاح: {}".format(reason))
    port = local_models._port_for("text")
    user = build_user_prompt(task, screen, history_lines, stuck, notes)
    text = local_models._chat(port, DIVE_SYSTEM, user, timeout=120)
    return parse_decision(text)


def parse_decision(text):
    """
    تحليل رد النموذج إلى قرار dict — يتسامح مع كلام زائد حول JSON
    (سلوك النماذج الصغيرة): يلتقط أول قوسين متوازنين ويعيّن القيم الناقصة.
    يرفع ValueError إذا لم يجد JSON إطلاقاً.
    """
    if not text or not str(text).strip():
        raise ValueError("رد فارغ من النموذج")
    m = re.search(r"\{.*\}", str(text), re.DOTALL)
    if not m:
        raise ValueError("النموذج لم يعد JSON: {}".format(str(text)[:150]))
    try:
        obj = json.loads(m.group(0))
    except ValueError:
        raise ValueError("JSON غير صالح: {}".format(m.group(0)[:150]))
    if not isinstance(obj, dict) or not obj.get("action"):
        raise ValueError("الرد بلا action: {}".format(str(obj)[:120]))
    if not isinstance(obj.get("args"), dict):
        obj["args"] = {}
    obj.setdefault("reason", "")
    return obj


# ================= ملخص شاشة للسياق (مضغوط جداً) =================

def screen_summary(screen):
    """سطر واحد يلخص الشاشة — يُستخدم في سجل الحلقة وذاكرة التعلم"""
    if not screen or not screen.get("ok"):
        return u"شاشة غير مقروءة"
    app = screen.get("app_label") or screen.get("app") or u"غير معروف"
    return u"{} — {} عنصر مرقم".format(app, len(screen.get("marks") or []))
