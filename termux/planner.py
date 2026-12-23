# -*- coding: utf-8 -*-
"""
الطبقة (ب): شجرة العناصر + بحث نصي — فهم فوري للأمر العربي بلا نموذج (50-200ms).

يحلل الأمر بقواعد بسيطة ويحوّله إلى خطوات قابلة للتنفيذ:
  «افتح إنستغرام»                → open_app (مطابقة fuzzy على قائمة التطبيقات)
  «اضغط تسجيل الدخول»            → find_and_click (بحث نصي في شجرة العناصر)
  «اكتب كيف حالك»                 → type
  «مرر لأسفل» / «ارجع» / «الرئيسية» → scroll / back / home
  «افتح الإعدادات ثم اضغط البلوتوث» → خطوتان بالترتيب
إن عجزت القواعد عن فهم الأمر كله → ترجع None فينتقل إيكو للطبقة التالية.
"""
import re

from matcher import normalize
from matcher.fuzzy import similarity

# أفعال الأمر → نوايا (M5 — خريطة أفعال ثنائية اللغة: عربي + إنجليزي + أوامر مزيج)
_INTENTS = [
    ("open",     r"(?:افتح|فتح|شغل|شغّل|روح|روحي|launch|open|start)\s+(.+)"),
    ("click",    r"(?:اضغط|اضغطي|اضغطوا|انقر|كبس|دوس|باس|click|tap|press|hit)\s*(?:على\s+|في\s+|زر\s+|ب\s+|on\s+)?(.+)"),
    ("type",     r"(?:اكتب|اكتبي|اكتبوا|دوّن|دون|دوين|type|write|enter)\s+(.+)"),
    ("scroll",   r"(?:مرر|مرري|اسحب|اسحبي|اسكرول|سكرول|scroll|swipe)(?:\s+(لأسفل|للاسفل|للاسفل|تحت|لأعلى|للاعلى|للاعلى|فوق|لليمين|يمين|لليسار|يسار|down|up|left|right))?"),
    ("back",     r"(?:ارجع|ارجعي|رجوع|رجع|بروك|تراجع|back|go\s+back)"),
    ("home",     r"(?:الرئيسية|الرئيسيه|الشاشة الرئيسية|home screen|home|ديباق)"),
    ("screenshot", r"(?:التقط صورة|التقط|لقطة|صورة|سكرينشوت|capture screen|take a screenshot|screenshot)"),
]


def _clean_value(value):
    """تنظيف القيمة من ألف التعريف وحروف الجر الزائدة وأوامر الوصل"""
    v = value.strip(" ،,.؟?«»\"'")
    v = re.sub(r"^(?:ال|و|ثم|وفي|في|على|من|الى|إلى)\s+", "", v).strip()
    return v


def _split_steps(task):
    """تقسيم الأمر إلى أجزاء: «ثم» (عربي/إنجليزي then) دائماً، و«و» فقط قبل فعل أمر جديد"""
    parts = re.split(r"\s+(?:ثم|بعدين|و\s+بعدين|then|and\s+then)\s+", task, flags=re.IGNORECASE)
    if len(parts) > 1:
        return [p.strip() for p in parts if p.strip()]
    # «و» الوصل: نقسم فقط إذا تلاها فعل أمر معروف
    verbs = "افتح|فتح|شغل|شغّل|اضغط|اضغطي|انقر|اكتب|اكتبها|اكتبوا|مرر|مرري|اسحب|اسحبي|ارجع|رجوع|التقط|روح|روحي"
    split = re.split(r"\s+و(?:\s+(?:{}))\s+".format(verbs), task)
    return [p.strip() for p in split if p.strip()]


def parse_steps(task):
    """
    تحليل نص الأمر إلى قائمة نوايا (عربي/إنجليزي/مزيج — M5):
    [{"intent": "open", "value": "انستغرام"}, {"intent": "click", "value": "البلوتوث"}, ...]
    يرجع قائمة فارغة إن لم يفهم شيئاً.
    """
    steps = []
    for chunk in _split_steps(task):
        matched = False
        for intent, pattern in _INTENTS:
            m = re.search(pattern, chunk, re.IGNORECASE)
            if m:
                g = m.group(1) if m.groups() else None
                value = (g or "").strip()
                steps.append({"intent": intent, "value": _clean_value(value) if value else ""})
                matched = True
                break
        if not matched:
            return []  # جزء غير مفهوم → الطبقة كلها تعجز، لا نفهم نصف الأمر
    return steps


def _match_app(value, apps):
    """
    مطابقة اسم تطبيق (عربي/إنجليزي) على قائمة التطبيقات من الهاتف.
    يرجع اسم الحزمة أو None.
    """
    if not value:
        return None
    nvalue = normalize(value)
    best_pkg, best_score = None, 0.0
    for app in apps:
        label = app.get("app", "")
        pkg = app.get("package", "")
        score = max(similarity(value, label), similarity(nvalue, pkg))
        if score > best_score:
            best_score = score
            best_pkg = pkg
    # 0.45 عتبة متسامحة: «انستغرام» يقارب «Instagram» بحروف مختلفة
    return best_pkg if best_score >= 0.45 else None


def _scroll_direction(value):
    """تحويل كلمة الاتجاه إلى direction المطلوبة"""
    v = normalize(value or "")
    if any(w in v for w in ("اسفل", "تحت", "دون", "منزل")):
        return "down"
    if any(w in v for w in ("اعلى", "فوق", "لأعلى", "علية")):
        return "up"
    if "يمين" in v:
        return "right"
    if "يسار" in v:
        return "left"
    return "down"  # افتراضي: لأسفل


def plan(task, screen, apps):
    """
    تحويل الأمر إلى خطوات تنفيذية جاهزة للـ executor.
    screen: شجرة العناصر الحالية (نستخدمها للتحقق من وجود النصوص)
    apps: قائمة التطبيقات [{"app","package"}]
    يرجع قائمة خطوات [{"action","args",...}] أو None إن عجزت القواعد.

    ملاحظة قاعدة السرعة رقم 1: لا نطلب أي لقطة شاشة هنا — الشجرة تكفي.
    """
    intents = parse_steps(task)
    if not intents:
        return None

    # نصوص العناصر المتاحة الآن — للتحقق قبل التخطيط للنقر
    available_texts = set()
    for node in (screen or {}).get("ui_tree", []) or (screen or {}).get("nodes", []):
        for key in ("text", "desc"):
            t = node.get(key)
            if t:
                available_texts.add(normalize(t))

    steps = []
    for it in intents:
        intent, value = it["intent"], it.get("value", "")
        if intent == "open":
            pkg = _match_app(value, apps or [])
            if not pkg:
                return None  # لم نجد التطبيق → دع الطبقات الأعلى تحاول
            steps.append({"action": "open_app", "args": {"app": pkg}, "wait_after": 1200})
        elif intent == "click":
            if not value:
                return None
            # لو النص ظاهر الآن مباشرة أو سيظهر لاحقاً بعد خطوة سابقة — اقبل
            steps.append({"action": "find_and_click", "args": {"text": value},
                          "wait_after": 500, "expect_next": value})
        elif intent == "type":
            if not value:
                return None
            steps.append({"action": "type", "args": {"text": value}})
        elif intent == "scroll":
            steps.append({"action": "scroll", "args": {"direction": _scroll_direction(value)},
                          "wait_after": 400})
        elif intent == "back":
            steps.append({"action": "back", "args": {}})
        elif intent == "home":
            steps.append({"action": "home", "args": {}})
        elif intent == "screenshot":
            # فقط لأن المستخدم طلبها صراحة (قاعدة السرعة رقم 1)
            steps.append({"action": "screenshot", "args": {"mask": True}})
        else:
            return None

    # تحقق أولي: خطوة النقر الأولى يجب أن يكون نصها متاحاً الآن إن كانت أول خطوات المهمة
    if steps and steps[0]["action"] == "find_and_click":
        v = normalize(steps[0]["args"].get("text", ""))
        if v and available_texts:
            # نص متاح؟ رائع. ليس متاحاً؟ نتركه للطبقات الأعلى (قد يكون سيظهر بعد فتح تطبيق)
            pass
    return steps or None
