# -*- coding: utf-8 -*-
"""
اختبارات وحدات سريعة للوكيل — تعمل بلا هاتف وبلا مفتاح وبلا إنترنت.
التشغيل (داخل مجلد termux):
    python test_units.py
إذا رأيت «كل الاختبارات نجحت» فملفات الوكيل سليمة على جهازك.
"""
import json
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import brain
import learning
import security

# ١) اختبار تطبيع النص العربي في learning
n1 = learning.normalize("إِفتَح إنستغرام")
n2 = learning.normalize("افتح انستغرام")
assert n1 == n2, "التطبيع مختلف: {!r} vs {!r}".format(n1, n2)
print("اختبار التطبيع العربي: ناجح ->", n1)

# ٢) اختبار الحفظ والمطابقة التقريبية (fuzzy)
learning.DB_PATH = os.path.join(tempfile.gettempdir(), "test_tasks.db")
if os.path.exists(learning.DB_PATH):
    os.remove(learning.DB_PATH)
learning.init()
learning.save(
    "افتح إنستغرام",
    [
        {"action": "open_app", "args": {"app": "com.instagram.android"}},
        {"action": "wait", "args": {"ms": 1000}},
    ],
    True,
    "com.instagram.android",
)
learning.save("افتح واتساب", [{"action": "open_app", "args": {"app": "com.whatsapp"}}],
              True, "com.whatsapp")

match, ratio = learning.find_similar("افتح انستغرام")  # بدون همزة "إ"
assert match is not None, "لم تجد مهمة مشابهة"
assert ratio >= 0.85, "التشابه منخفض: {}".format(ratio)
print("اختبار المطابقة التقريبية: ناجح (تشابه {:.0%}) للمهمة: {}".format(ratio, match["command"]))

match2, ratio2 = learning.find_similar("افتح الإعدادات")
assert match2 is None, "يجب ألا تطابق الإعدادات مع إنستغرام (تشابه {})".format(ratio2)
print("اختبار عدم المطابقة الخاطئة: ناجح (أعلى تشابه {:.0%} دون العتبة)".format(ratio2))

# ٣) اختبار إعادة التنفيذ بخطوة مزيّفة
fake_results = learning.replay(match["actions"], lambda a, b: {"ok": True})
assert len(fake_results) == 2 and all(r["ok"] for r in fake_results)
print("اختبار إعادة الخطوات: ناجح")

# ٤) اختبار تحليل رد النموذج (JSON داخل أسوار كود أو شبه ذلك)
d1 = brain._clean_json_text(
    '```json\n{"action": "tap", "args": {"x": 540, "y": 1200}, "reason": "زر تسجيل الدخول"}\n```'
)
obj = json.loads(d1)
assert obj["action"] == "tap"
print("اختبار تنظيف رد النموذج: ناجح ->", obj["action"])

# ٥) اختبار أمان وفحص الأوامر
decision, reason = security.check_command("احذف المحادثات القديمة")
assert decision == "ask", "يجب طلب تأكيد لأمر فيه حذف، جاء: {} {}".format(decision, reason)
print("اختبار طلب التأكيد: ناجح ->", reason)

decision2, _ = security.check_command("افتح إنستغرام")
assert decision2 == "allow"
decision3, reason3 = security.check_command("فرمت الهاتف")
assert decision3 == "deny", "يجب رفض أمر الفرمت، جاء: {}".format(decision3)
print("اختبار الرفض الفوري: ناجح ->", reason3)

# ٦) إحصائيات
stats = learning.stats()
assert stats["total"] == 2 and stats["successful"] == 2
print("اختبار الإحصائيات: ناجح ->", json.dumps(stats["top_apps"], ensure_ascii=False))

print("")
print("كل الاختبارات نجحت.")
