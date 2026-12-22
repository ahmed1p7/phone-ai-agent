# -*- coding: utf-8 -*-
"""
اختبارات وحدات إيكو — تعمل بلا هاتف وبلا إنترنت وبلا نماذج.
التشغيل (داخل مجلد termux):
    python test_units.py
إذا رأيت «كل الاختبارات نجحت» فملفات إيكو سليمة على جهازك.
"""
import json
import os
import sys
import tempfile

# مجلد بيانات مؤقت للاختبارات حتى لا نلمس /sdcard ولا بيانات حقيقية
TEST_DATA = tempfile.mkdtemp(prefix="eiko_test_")
os.environ["EIKO_DATA_DIR"] = TEST_DATA

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import executor
import learning
import matcher
import pattern_detector
import performance
import planner
import security
import voice
import brain
import paths

PASSED = 0


def ok(name, detail=""):
    global PASSED
    PASSED += 1
    print("✓ {}: {}".format(name, detail))


# ١) اختبار تطبيع النص العربي (تشكيل، أ/إ/آ، ة/ه، ى/ي)
n1 = matcher.normalize("إِفتَح الإعدادات العَامّة")
n2 = matcher.normalize("افتح الاعدادات العامه")
assert n1 == n2, "التطبيع مختلف: {!r} vs {!r}".format(n1, n2)
n3 = matcher.normalize("إلى العليا")
n4 = matcher.normalize("الي العليا")
assert n3 == n4
ok("تطبيع النص العربي", n1)

# ٢) الكلمات المفتاحية تتجاهل أفعال الأوامر
kws = matcher.keywords("افتح إنستغرام ثم اضغط تسجيل الدخول")
assert "افتح" not in kws and "اضغط" not in kws, str(kws)
assert "انستغرام" in kws and "تسجيل" in kws, str(kws)
ok("استخراج الكلمات المفتاحية", " ".join(kws))

# ٣) المطابقة التقريبية (fuzzy) — نص متشابه حرفياً ومتشابه بكلمات
assert matcher.similarity("افتح انستغرام", "افتح إنستغرام") > 0.9
assert matcher.similarity("شغل الانستغرام", "افتح انستغرام") >= 0.5  # كلمة واحدة مشتركة
best, score = matcher.find_best("انستغرام", ["واتساب", "إنستغرام", "كاميرا"])
assert best == "إنستغرام" and score > 0.7
ok("المطابقة التقريبية fuzzy", "أفضل مطابقة: {} ({:.0%})".format(best, score))

# ٤) الذاكرة: الحفظ والمطابقة والإحصاءات والموثوقية
learning.DB_PATH = os.path.join(TEST_DATA, "tasks.db")
learning.init()
learning.save(
    "افتح إنستغرام",
    [
        {"action": "open_app", "args": {"app": "com.instagram.android"}},
        {"action": "tap", "args": {"x": 540, "y": 1200}},
        {"action": "wait", "args": {"ms": 1000}},
    ],
    True, "com.instagram.android", (1080, 2400),
)
learning.save("افتح واتساب", [{"action": "open_app", "args": {"app": "com.whatsapp"}}],
              True, "com.whatsapp")

match, ratio = learning.find_similar("افتح انستغرام")  # قريبة جداً
assert match is not None and ratio >= 0.85, "لم تجد مهمة مشابهة ({})".format(ratio)
ok("ذاكرة إيكو: مطابقة مهمة", "«{}» ({:.0%})".format(match["command"], ratio))

match2, ratio2 = learning.find_similar("افتح الإعدادات")
assert match2 is None, "يجب ألا تطابق الإعدادات مع إنستغرام ({})".format(ratio2)
ok("ذاكرة إيكو: لا تطابق خاطئ", "أعلى تشابه {:.0%} دون العتبة".format(ratio2))

# الخطوة المحفوظة tap حُفظت بإحداثيات نسبية (rel)
tap_step = [s for s in match["actions"] if s["action"] == "tap"][0]
assert "rel" in tap_step, "tap بلا إحداثيات نسبية"
assert abs(tap_step["rel"]["rx"] - 0.5) < 0.01
assert abs(tap_step["rel"]["ry"] - 0.5) < 0.01
ok("حفظ الموقع النسبي rel", json.dumps(tap_step["rel"]))

# الإحصاءات وتتبع التشغيل والموثوقية
stats = learning.stats()
assert stats["total"] == 2 and stats["successful"] == 2
learning.record_run(match["id"], True)
learning.record_run(match["id"], True)
# نجاح >95% بعد ≥10 مرات: نكمل 8 محاولات ناجحة إضافية
for _ in range(8):
    learning.record_run(match["id"], True)
assert learning.mark_trusted_if_eligible(match["id"]) is True
m, _r = learning.find_similar("افتح انستغرام")
assert m["trusted"] is True
ok("ترقية المهمة إلى موثوقة (>95% بعد 10 مرات)")

# ٥) محلل القواعد (الطبقة ب): فهم أوامر عربية بلا نموذج
steps = planner.parse_steps("افتح إنستغرام")
assert len(steps) == 1 and steps[0]["intent"] == "open"
assert "انستغرام" in steps[0]["value"] or steps[0]["value"]
steps = planner.parse_steps("اضغط على تسجيل الدخول")
assert steps[0]["intent"] == "click" and "تسجيل" in steps[0]["value"]
steps = planner.parse_steps("اكتب كيف حالك")
assert steps[0]["intent"] == "type" and steps[0]["value"] == "كيف حالك"
steps = planner.parse_steps("مرر لأسفل")
assert steps[0]["intent"] == "scroll"
steps = planner.parse_steps("ارجع")
assert steps[0]["intent"] == "back"
steps = planner.parse_steps("افتح الإعدادات ثم اضغط البلوتوث")
assert len(steps) == 2 and steps[0]["intent"] == "open" and steps[1]["intent"] == "click"
steps = planner.parse_steps("قل لي نكتة عن الحياة")
assert steps == []  # غير مفهوم → الطبقة تعجز بسلام
ok("محلل القواعد (الطبقة ب)", "أمر مركب من خطوتين فُهم صحيحاً")

# خطة تنفيذية مع قائمة تطبيقات وهمية (تسميات كما تظهر على هاتف عربي)
fake_apps = [{"app": "إنستغرام", "package": "com.instagram.android"},
             {"app": "واتساب", "package": "com.whatsapp"}]
fake_screen = {"ok": True, "size": [1080, 2400],
               "ui_tree": [{"id": 1, "text": "تسجيل الدخول", "c": [540, 800], "clickable": True}],
               "nodes": [], "active_package": "x", "activity": "y"}
plan = planner.plan("افتح انستغرام", fake_screen, fake_apps)
assert plan is not None and plan[0]["action"] == "open_app"
assert plan[0]["args"]["app"] == "com.instagram.android"
ok("تخطيط الطبقة ب", "open_app → " + plan[0]["args"]["app"])

# ٦) المنفذ: بحث نصي في الشجرة + fallback الموقع النسبي + التحقق
node = executor.find_node(fake_screen, "تسجيل الدخول")
assert node is not None and node["id"] == 1
node = executor.find_node(fake_screen, "تسجيل دخول")  # بدون «ال»
assert node is not None, "المطابقة الجزئية يجب أن تجد النص"
node = executor.find_node(fake_screen, "شيء غير موجود إطلاقاً")
assert node is None
ok("البحث عن عنصر بالاسم في الشجرة")

# fallback الموقع النسبي: نفس النسبة على شاشة بدقة مختلفة
r_action, r_args = executor.resolve_step(
    {"action": "tap", "args": {"x": 540, "y": 1200},
     "rel": {"rx": 0.5, "ry": 0.5}}, {"size": [720, 1600], "ui_tree": []})
assert r_action == "tap" and r_args["x"] == 360 and r_args["y"] == 800
ok("fallback الموقع النسبي", "540→360 على شاشة 720px")

# التحقق: ظهور نص جديد بعد الخطوة = خطوة ناجحة
before = {"ui_tree": [{"id": 1, "text": "تسجيل الدخول"}]}
after = {"ui_tree": [{"id": 1, "text": "تسجيل الدخول"},
                     {"id": 2, "text": "رقم الهاتف"}]}
assert executor.verify_step(before, after, expect="رقم الهاتف") is True
assert executor.verify_step(before, before) is False  # لا تغيير = غير مُتحقق
ok("التحقق من نجاح الخطوة (بلا صورة)")

# تنفيذ خطوات بخادم وهمي (بدون هاتف)
calls = []
def fake_do(action, args):
    calls.append((action, args))
    return {"ok": True}

def fake_screen_fn():
    return {"size": [1080, 2400],
            "ui_tree": [{"id": 7, "text": "موافق", "c": [540, 900], "clickable": True}]}

ok_run, executed, failures = executor.run_steps(
    [{"action": "find_and_click", "args": {"text": "موافق"}}],
    fake_do, fake_screen_fn, delay_between=0,
)
assert ok_run and executed and executed[0]["action"] == "click_node"
assert calls[0][0] == "click_node"
ok("التنفيذ بالعناصر (find_and_click → click_node)")

# ٧) كاشف الأنماط: تكرار 3 مرات خلال 24 ساعة → اقتراح
pattern_detector.DB_PATH = learning.DB_PATH  # نفس قاعدة الاختبار
sig_actions = [{"action": "open_app", "args": {"app": "com.whatsapp"}}]
assert pattern_detector.observe(sig_actions) is False  # 1
assert pattern_detector.observe(sig_actions) is False  # 2
assert pattern_detector.observe(sig_actions) is True   # 3 → اقترح الحفظ
assert pattern_detector.observe(sig_actions) is False  # 4 → لا تكرر الاقتراح
ok("كاشف الأنماط (تكرار 3 خلال 24 ساعة → اقتراح)")

# بصمة مختلفة بإزاحة نقر صغيرة → نفس البصمة (شبكة 48px)
a = [{"action": "tap", "args": {"x": 540, "y": 1200}}]
b = [{"action": "tap", "args": {"x": 552, "y": 1212}}]
assert pattern_detector._signature(a) == pattern_detector._signature(b)
ok("بصمة التسلسل تتسامح مع انزياح النقر")

# ٨) سجل الأداء + التقرير
performance.PERF_LOG = os.path.join(TEST_DATA, "performance.log")
performance.log_run("افتح واتساب", "أ", 45, True, 2, "موثوقة")
performance.log_run("اضغط موافق", "ب", 180, True, 1)
performance.log_run("أمر صعب", "-", 3200, False, 0, "لم تنجح أي طبقة")
rep = performance.report(days=7)
assert rep["total"] == 3
assert rep["per_layer"]["أ"]["count"] == 1
assert 0 < rep["under_300ms"] < 100
assert rep["under_2000ms"] > 60
ok("سجل الأداء والتقرير", "3 مهام: 67% تحت 300ms")

# ٩) الأمان: التأكيد والرفض والتطبيقات المحمية
decision, reason = security.check_command("احذف المحادثات القديمة")
assert decision == "ask", "يجب طلب تأكيد لأمر فيه حذف: {}".format(reason)
decision2, _ = security.check_command("افتح إنستغرام")
assert decision2 == "allow"
decision3, reason3 = security.check_command("فرمت الهاتف")
assert decision3 == "deny", "يجب رفض أمر الفرمت"
# التطبيقات المحمية (بنوك/محافظ) — منع فوري
security.CONFIG["protected_apps"] = ["com.bank.app"]
d4, _ = security.check_action("open_app", {"app": "com.bank.app"})
assert d4 == "deny", "التطبيق المحمي يجب أن يُرفض"
d5, _ = security.check_action("open_app", {"app": "com.whatsapp"})
assert d5 == "allow"
ok("الأمان: تأكيد + رفض + تطبيقات محمية")

# ١٠) كلمة التنبيه «يا إيكو» (الخطوة 7)
cmd = voice.extract_command("يا إيكو افتح واتساب")
assert cmd == "افتح واتساب", "النتيجة: {!r}".format(cmd)
cmd2 = voice.extract_command("إيكو افتح واتساب")
assert cmd2 == "افتح واتساب"
cmd3 = voice.extract_command("افتح واتساب من دون نداء")
assert cmd3 is None, "بلا نداء يجب أن يرجع None"
ok("كلمة التنبيه يا إيكو", cmd)

# ١١) تنظيف رد النموذج (للطبقات ج/د/هـ)
d1 = brain._clean_json_text(
    '```json\n{"action": "tap", "args": {"x": 540, "y": 1200}, "reason": "زر تسجيل الدخول"}\n```'
)
obj = json.loads(d1)
assert obj["action"] == "tap"
ok("تنظيف رد النموذج")

# ١٢) مسارات التدريب (الخطوة 3) — بلا هاتف
from training import trajectory_db, failure_learner
trajectory_db.DB_PATH = os.path.join(TEST_DATA, "trajectories.db")
trajectory_db.init()
tid = trajectory_db.save_trajectory(
    "فتح واتساب",
    [{"action": "open_app", "args": {"app": "com.whatsapp"}}],
    source="demo",
)
assert trajectory_db.find_by_name("فتح واتساب") is not None
trajs = trajectory_db.list_trajectories()
assert trajs[0]["task_name"] == "فتح واتساب"
# متعلم الإخفاق: 3 إخفاقات → اقتراح التعليم
assert failure_learner.record_failure("مهمة صعبة") is False
assert failure_learner.record_failure("مهمة صعبة") is False
assert failure_learner.record_failure("مهمة صعبة") is True
failure_learner.reset("مهمة صعبة")
assert failure_learner.failure_count("مهمة صعبة") == 0
ok("قاعدة المسارات + متعلم الإخفاق (3 إخفاقات → تعليم)")

# ١٣) مسارات بيانات إيكو في مجلد الاختبار (لا /sdcard أثناء الاختبار)
assert paths.DATA_DIR == TEST_DATA
ok("مجلد البيانات قابل للتوجيه (اختبار بلا هاتف)")

print()
print("=" * 48)
print("كل الاختبارات نجحت ({} اختباراً).".format(PASSED))
print("=" * 48)
