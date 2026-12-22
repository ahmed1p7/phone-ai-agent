# -*- coding: utf-8 -*-
"""
المرحلة 5 — الأمان:
- قائمة التطبيقات المسموحة/الممنوعة (config.json)
- طلب تأكيد قبل الأوامر والإجراءات الخطيرة
- كلمات تفتيش في نص الأمر ترفضه أو تطلب تأكيده قبل البدء
"""
import json
import os

HERE = os.path.dirname(os.path.abspath(__file__))
CONFIG_PATH = os.path.join(HERE, "config.json")

DEFAULTS = {
    # فارغة = كل التطبيقات مسموحة. لو وضعت أسماء حزم هنا:
    # فالتطبيقات خارجها تحتاج تأكيداً قبل الفتح.
    "allowed_apps": [],
    # ممنوعة نهائياً — انسخ اسم الحزمة من قائمة /apps وضعها هنا.
    "blocked_apps": [],
    # أي من هذه الكلمات في نص الأمر أو في نص يوشك الوكيل لكتابته → طلب تأكيد.
    "confirm_words": ["حذف", "تحويل", "شراء", "دفع", "شحن", "إرسال", "ارسال", "كلمة المرور", "الرقم السري"],
    # أي من هذه الكلمات في نص الأمر → رفض فوري.
    "blocked_words": ["فرمت", "فورمات", "فرمته"],
    # أقصى عدد خطوات للنموذج في المهمة الواحدة (حماية من الدوران اللانهائي).
    "max_steps": 12,
    # حد التشابه لإعادة استخدام مهمة محفوظة (0.85 = تشابه 85%).
    "replay_similarity": 0.85,
}


def load_config():
    config = dict(DEFAULTS)
    try:
        with open(CONFIG_PATH, "r", encoding="utf-8") as f:
            user = json.load(f)
        config.update(user)
    except FileNotFoundError:
        # أول تشغيل: نكتب ملف الإعدادات ليعدله المستخدم
        with open(CONFIG_PATH, "w", encoding="utf-8") as f:
            json.dump(config, f, ensure_ascii=False, indent=2)
    except json.JSONDecodeError:
        print("تحذير: config.json فيه خطأ JSON — سنستخدم الإعدادات الافتراضية.")
    return config


CONFIG = load_config()


def _contains(haystack, needle):
    return needle.lower() in haystack.lower()


def check_command(task):
    """
    فحص نص الأمر قبل بدء المهمة.
    يرجع (القرار, السبب): القرار "allow" أو "ask" أو "deny"
    """
    for word in CONFIG.get("blocked_words", []):
        if _contains(task, word):
            return "deny", "الأمر يحتوي كلمة ممنوعة: «{}»".format(word)
    for word in CONFIG.get("confirm_words", []):
        if _contains(task, word):
            return "ask", "الأمر يتضمن إجراءً حساساً: «{}»".format(word)
    return "allow", ""


def check_app(app_query):
    """
    فحص فتح تطبيق. يرجع (القرار, السبب).
    - القائمة السوداء → رفض فوري.
    - القائمة البيضاء فارغة → سماح.
    - القائمة البيضاء ممتلئة والتطبيق خارجها → طلب تأكيد.
    """
    q = (app_query or "").lower()
    if not q:
        return "allow", ""
    for blocked in CONFIG.get("blocked_apps", []):
        if blocked.lower() in q or q in blocked.lower():
            return "deny", "التطبيق «{}» في القائمة الممنوعة".format(app_query)
    allowed = CONFIG.get("allowed_apps", [])
    if allowed:
        for a in allowed:
            if a.lower() in q or q in a.lower():
                return "allow", ""
        return "ask", "التطبيق «{}» ليس في قائمة التطبيقات المسموحة".format(app_query)
    return "allow", ""


def check_action(action, args):
    """
    فحص إجراء أثناء التنفيذ. يرجع (القرار, السبب).
    """
    args = args or {}
    if action == "open_app":
        app = args.get("app", args.get("package", ""))
        return check_app(str(app))
    if action == "type":
        text = str(args.get("text", ""))
        for word in CONFIG.get("confirm_words", []):
            if _contains(text, word):
                return "ask", "النص الموشك على الكتابة يتضمن «{}»".format(word)
    return "allow", ""


def confirm(question):
    """
    طلب تأكيد كتابي من المستخدم في الوضع النصي.
    يرجع True عند الموافقة.
    """
    try:
        answer = input("تأكيد مطلوب — {}. للموافقة اكتب (نعم) ثم Enter: ".format(question)).strip()
    except EOFError:
        return False
    return answer in ("نعم", "ن", "ايوه", "ايه", "y", "yes")
