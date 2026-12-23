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
  python eiko.py "اضغط تسجيل الدخول" --verbose
  python eiko.py --listen            # وضع الاستماع: «يا إيكو افتح واتساب»
  python eiko.py --interactive        # محادثة نصية سطر بسطر
  python eiko.py --stats              # إحصائيات الذاكرة
  python eiko.py --layers             # حالة الطبقات الخمس
  python eiko.py --report             # تقرير الأداء الأسبوعي
  python train.py demo "اسم_المهمة"   # تعليم مهمة جديدة (وضع العرض)
"""
import argparse
import base64
import json
import os
import sys
import time

import brain
import executor
import learning
import local_models
import pattern_detector
import performance
import phone
import planner
import secrets_store
import security
import voice
import paths


# ================= أدوات مساعدة =================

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
    decision, reason = security.check_action(action, args)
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
    return phone.do(action, args)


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

def _llm_loop(task, think_fn, wants_image, verbose=False, confirm_fn=None, verify_fn=None):
    """
    حلقة Observe → Think → Act → Verify لأي طبقة نموذج (ج/د/هـ).
    think_fn(screen, image, history) → قرار {"action","args","reason"}
    wants_image: الطبقات البصرية (د/هـ) تلتقط لقطة محجوبة الحساس كل خطوة.
    """
    executed = []
    history = []
    done_info = None
    image = (None, None)
    max_steps = int(security.CONFIG.get("max_steps", 12))

    for step in range(1, max_steps + 1):
        # مراقبة: شجرة العناصر أولاً — الصورة فقط للطبقات البصرية
        try:
            screen = phone.screen()
        except Exception as e:
            print("تعذر الاتصال بالتطبيق: {}".format(e))
            break
        if not screen.get("ok"):
            print("تعذر قراءة الشاشة: " + str(screen.get("error")))
            break

        if wants_image and image[0] is None:
            image = _capture_masked()

        # تفكير
        try:
            d = think_fn(screen, image, "\n".join(history[-8:]))
        except Exception as e:
            print("خطأ من النموذج: " + str(e))
            break
        action = d.get("action", "")
        args = d.get("args") or {}
        print("[خطوة {}] {} {} — {}".format(
            step, action, json.dumps(args, ensure_ascii=False), d.get("reason", "")))

        if action == "done":
            done_info = args
            break

        # تنفيذ
        if action == "screenshot":
            image = _capture_masked()
            history.append("خطوة {}: التقطت صورة (محجوبة الحساس) وستُرفق في الخطوة التالية".format(step))
            continue

        res = _execute(action, args, confirm_fn)
        executed.append({"action": action, "args": args})
        if res.get("ok"):
            history.append("خطوة {}: {} {} → نجاح".format(
                step, action, json.dumps(args, ensure_ascii=False)))
        else:
            history.append("خطوة {}: {} {} → فشل: {}".format(
                step, action, json.dumps(args, ensure_ascii=False), res.get("error")))
        if verbose:
            print("    النتيجة: " + ("نجاح" if res.get("ok") else "فشل: " + str(res.get("error"))))
        # تحديث الصورة للطبقات البصرية بعد كل إجراء
        if wants_image:
            image = (None, None)

    # التحقق النهائي — من الشجرة أو من النموذج
    success = None
    summary = ""
    if done_info is not None:
        success = bool(done_info.get("success", False))
        summary = str(done_info.get("detail", ""))
    if verify_fn is not None:
        try:
            final_screen = phone.screen()
            if final_screen.get("ok"):
                v = verify_fn(task, final_screen)
                success = v.get("success", success)
                summary = v.get("summary", "") or summary
        except Exception as e:
            if verbose:
                print("تعذر التحقق النهائي: " + str(e))
    if success is None:
        success = False
        summary = summary or "انتهت الخطوات دون تأكيد الإنجاز"
    return bool(success), executed, summary or ("تم التنفيذ" if success else "لم يكتمل التنفيذ")


# ================= المهمة الكاملة — سلّم الطبقات =================

def run_task(task, use_replay=True, verbose=False, confirm_fn=None):
    started = time.time()
    print()
    print("=" * 48)
    print("المهمة: " + task)
    print("=" * 48)

    # (0) الفحص الأمني لنص الأمر
    decision, reason = security.check_command(task)
    if decision == "deny":
        print("مرفوض: " + reason)
        return {"success": False, "summary": "مرفوض أمنياً: " + reason}
    if decision == "ask":
        ok = confirm_fn(reason) if confirm_fn is not None else security.confirm(reason)
        if not ok:
            print("ألغيت المهمة قبل البدء.")
            return {"success": False, "summary": "ألغاها المستخدم"}

    max_steps = int(security.CONFIG.get("max_steps", 12))
    sim_threshold = float(security.CONFIG.get("replay_similarity", 0.85))
    screen_size = None
    last_app = ""
    apps_list = []

    # ============ (أ) مطابقة مهمة محفوظة — الهدف < 50ms ============
    if use_replay:
        t_a = time.time()
        match, ratio = learning.find_similar(task, sim_threshold)
        if match:
            print("ذاكرة: مهمة مشابهة (تشابه {:.0%}{}) — «{}»".format(
                ratio, " موثوقة" if match.get("trusted") else "", match["command"]))
            print("إعادة الخطوات المحفوظة فوراً بدون أي نموذج...")
            ok, executed, failures = executor.run_saved(
                match, lambda a, b: _execute(a, b, confirm_fn),
                lambda: phone.screen(), verbose=verbose,
            )
            ms_a = (time.time() - t_a) * 1000
            learning.record_run(match["id"], ok)
            performance.log_run(task, "أ", ms_a, ok, len(executed),
                                "موثوقة" if match.get("trusted") else "")
            if ok:
                print("النتيجة: نجاح — إعادة فورية من الذاكرة ({:.0f}ms)".format(ms_a))
                pattern_detector.observe(executed)
                _promote_and_suggest()
                return {"success": True, "summary": "إعادة فورية من الذاكرة",
                        "steps": executed, "layer": "أ"}
            print("فشلت إعادة المهمة المحفوظة — ننتقل للطبقة (ب). " +
                  "; ".join(failures[:2]))
        else:
            # لا نسجل للسجل سوى محاولات التنفيذ الفعلية —
            # كي يبقى تقرير «% المهام المحلولة في كل طبقة» صادقاً
            print("(أ) لا مهمة محفوظة تشبه هذا الأمر — ننتقل للطبقة (ب).")

    # شاشة وتطبيقات للطبقات التالية
    try:
        screen = phone.screen()
        screen_size = screen.get("size") if screen.get("ok") else None
        last_app = screen.get("active_package") or screen.get("app", "")
    except Exception:
        screen = {}
    try:
        res_apps = phone.apps()
        if res_apps.get("ok"):
            apps_list = res_apps.get("apps", [])
    except Exception:
        pass

    # ============ (ب) شجرة العناصر + بحث نصي — الهدف 50-200ms ============
    t_b = time.time()
    steps = planner.plan(task, screen, apps_list)
    if steps:
        print("(ب) فهمت الأمر من شجرة العناصر — تنفيذ فوري بلا نموذج:")
        for s in steps:
            print("    → {} {}".format(s["action"], json.dumps(s.get("args", {}), ensure_ascii=False)))
        ok, executed, failures = executor.run_steps(
            steps, lambda a, b: _execute(a, b, confirm_fn),
            lambda: phone.screen(), verbose=verbose,
        )
        ms_b = (time.time() - t_b) * 1000
        performance.log_run(task, "ب", ms_b, ok, len(executed))
        if ok:
            print("النتيجة: نجاح من شجرة العناصر ({:.0f}ms)".format(ms_b))
            learning.save(task, executed, True, last_app, screen_size)
            print("ذاكرة: حُفظت المهمة ({} خطوة) — المرة القادمة فورية.".format(len(executed)))
            pattern_detector.observe(executed)
            _promote_and_suggest()
            return {"success": True, "summary": "من شجرة العناصر مباشرة",
                    "steps": executed, "layer": "ب"}
        print("(ب) عجزت القواعد عن إتمام المهمة — ننتقل للطبقة (ج). " +
              "; ".join(failures[:2]))
    else:
        print("(ب) لم تفهم قواعد النص هذا الأمر — ننتقل للطبقة (ج).")

    # ============ (ج) نموذج نصي محلي — الهدف 1-2 ثانية ============
    text_ok, text_why = local_models.available("text")
    if text_ok:
        print("(ج) شغّلت النموذج النصي المحلي (llama.cpp)...")
        t_c = time.time()
        try:
            ok, executed, summary = _llm_loop(
                task,
                lambda scr, img, hist: local_models.think_local(task, scr, hist, kind="text"),
                wants_image=False, verbose=verbose, confirm_fn=confirm_fn,
            )
        except Exception as e:
            ok, executed, summary = False, [], str(e)
        ms_c = (time.time() - t_c) * 1000
        performance.log_run(task, "ج", ms_c, ok, len(executed))
        if ok:
            print("النتيجة: نجاح من النموذج المحلي ({:.0f}ms)".format(ms_c))
            learning.save(task, executed, True, last_app, screen_size)
            pattern_detector.observe(executed)
            _promote_and_suggest()
            return {"success": True, "summary": summary, "steps": executed, "layer": "ج"}
        print("(ج) لم ينجز النموذج المحلي المهمة.")
    else:
        print("(ج) طبقة النموذج النصي غير متاحة — {}".format(text_why))

    # ============ (د) رؤية سحابية — فقط إذا لزم (مطفأة افتراضياً) ============
    cloud_on = bool(security.CONFIG.get("cloud_vision", False))
    cloud_key = bool(os.environ.get("GEMINI_API_KEY", ""))
    if cloud_on and cloud_key:
        note = "استنفدت خيارات شجرة العناصر والنموذج النصي — سبب استخدام الصورة"
        print("(د) {}: لقطة محجوبة الحساس تُرسل للرؤية السحابية.".format(note))
        apps_line = _apps_line()
        t_d = time.time()
        try:
            ok, executed, summary = _llm_loop(
                task,
                lambda scr, img, hist: brain.think(
                    task, scr, history=hist,
                    image_path=(img[1] if img and img[1] else None),
                    apps_line=apps_line),
                wants_image=True, verbose=verbose, confirm_fn=confirm_fn,
                verify_fn=lambda t, s: brain.verify(t, s),
            )
        except Exception as e:
            ok, executed, summary = False, [], str(e)
        ms_d = (time.time() - t_d) * 1000
        performance.log_run(task, "د", ms_d, ok, len(executed), note)
        if ok:
            print("النتيجة: نجاح من الرؤية السحابية ({:.0f}ms)".format(ms_d))
            learning.save(task, executed, True, last_app, screen_size)
            pattern_detector.observe(executed)
            _promote_and_suggest()
            return {"success": True, "summary": summary, "steps": executed, "layer": "د"}
        print("(د) لم تنجح الرؤية السحابية.")
    elif cloud_on and not cloud_key:
        print("(د) cloud_vision مفعّل لكن مفتاح GEMINI_API_KEY غير موجود — تتخطى الطبقة.")
    else:
        print("(د) الرؤية السحابية مطفأة افتراضياً — بلا أي اتصال خارجي في مسار التشغيل.")

    # ============ (هـ) رؤية محلية — فقط بدون إنترنت ============
    vision_ok, vision_why = local_models.available("vision")
    if vision_ok:
        print("(هـ) شغّلت نموذج الرؤية المحلي (بلا إنترنت) — لقطة محجوبة الحساس.")
        t_e = time.time()
        try:
            ok, executed, summary = _llm_loop(
                task,
                lambda scr, img, hist: local_models.think_local(
                    task, scr, hist, kind="vision",
                    image_b64=(img[0] if img and img[0] else None)),
                wants_image=True, verbose=verbose, confirm_fn=confirm_fn,
            )
        except Exception as e:
            ok, executed, summary = False, [], str(e)
        ms_e = (time.time() - t_e) * 1000
        performance.log_run(task, "هـ", ms_e, ok, len(executed),
                            "بلا إنترنت — رؤية محلية بعد استنفاد الشجرة")
        if ok:
            print("النتيجة: نجاح من الرؤية المحلية ({:.0f}ms)".format(ms_e))
            learning.save(task, executed, True, last_app, screen_size)
            pattern_detector.observe(executed)
            _promote_and_suggest()
            return {"success": True, "summary": summary, "steps": executed, "layer": "هـ"}
        print("(هـ) لم ينجز نموذج الرؤية المحلية المهمة.")
    else:
        print("(هـ) طبقة الرؤية المحلية غير متاحة — {}".format(vision_why))

    # ============ لم تنجح أي طبقة → اطلب تعليم المهمة (الخطوة 4) ============
    ms_total = (time.time() - started) * 1000
    performance.log_run(task, "-", ms_total, False, 0, "لم تنجح أي طبقة — يحتاج تعليماً")
    print("-" * 48)
    print("لم أعرف تنفيذ هذه المهمة بعد — علّمني إياها (وضع العرض):")
    print("  python train.py demo \"" + task + "\"")
    _record_failure(task)
    return {"success": False, "summary": "لم تنجح أي طبقة — علّمني المهمة", "steps": []}


def _promote_and_suggest():
    """ترقية المهام الموثوقة + عرض اقتراح تكرار التسلسل إن آن وقته"""
    promoted = pattern_detector.promote_trusted()
    for cmd in promoted:
        print("موثوقة: «{}» نجحت >95% بعد 10 مرات — تُنفَّذ دائماً من الذاكرة.".format(cmd))


def _record_failure(task):
    """تتبع الإخفاق (الخطوة 3 — failure_learner): بعد 3 إخفاقات اطلب وضع العرض"""
    try:
        from training import failure_learner
        if failure_learner.record_failure(task):
            print("فشلت هذه المهمة 3 مرات — آن وقت تعليمها بوضع العرض:")
            print("  python train.py demo \"" + task + "\"")
    except Exception:
        pass


# ================= وضع الاستماع الصوتي (الخطوة 7) =================

def listen_mode(use_replay=True, verbose=False, wake=True):
    """
    وضع الاستماع: كلمة التنبيه «يا إيكو» ثم الأمر.
    مثال صوتي: «يا إيكو افتح واتساب» — لا ينفذ شيء إلا بعد النداء.
    قل «توقف» للإنهاء.
    """
    if wake:
        print("وضع الاستماع الصوتي. انادي: «يا إيكو» ثم أمرك مباشرة.")
        voice.speak("إيكو جاهز. قل: يا إيكو، ثم أمرك.")
    else:
        print("وضع الاستماع الصوتي (بدون كلمة تنبيه) — كل كلامك أمر.")
        voice.speak("إيكو جاهز. تكلم بأمرك بعد نافذة الصوت.")
    while True:
        if wake:
            text = voice.listen_command()
            if not text:
                continue
        else:
            text = voice.listen_once()
            if not text:
                continue
        print("سمعت: " + text)
        if any(w in text for w in ("توقف", "خروج", "انهاء", "إيقاف", "ايقاف")):
            voice.speak("تم الإيقاف. إلى اللقاء.")
            break
        try:
            result = run_task(
                text,
                use_replay=use_replay,
                verbose=verbose,
                confirm_fn=_voice_confirm,
            )
            voice.speak(result.get("summary", "انتهى"))
            voice.notify("{}: {}".format(text, result.get("summary", "")))
        except KeyboardInterrupt:
            voice.speak("تم الإيقاف. إلى اللقاء.")
            break


def _voice_confirm(question):
    """تأكيد صوتي: ينطق السؤال ويستمع لنعم/لا"""
    voice.speak("تنبيه أمني: " + question + ". قل نعم للموافقة أو لا للرفض.")
    answer = voice.listen_once() or ""
    print("   جوابك الصوتي: " + answer)
    return any(w in answer for w in ("نعم", "ايوه", "ايه", "اوكي", "أوكي", "اوك"))


# ================= المحادثة النصية =================

def interactive_mode(use_replay=True, verbose=False):
    print("محادثة نصية. اكتب أمراً بالعربية، أو «خروج» للإنهاء.")
    while True:
        try:
            task = input("\nأمر> ").strip()
        except (EOFError, KeyboardInterrupt):
            print()
            break
        if not task:
            continue
        if task in ("خروج", "توقف", "انهاء"):
            break
        run_task(task, use_replay=use_replay, verbose=verbose)


# ================= نقطة البداية =================

def main():
    parser = argparse.ArgumentParser(
        description="إيكو — مساعد هاتفك الذكي: تحكم صوتي ونصي بسلّم طبقات سريع"
    )
    parser.add_argument("task", nargs="?", help="المهمة نصاً مثل: افتح إنستغرام")
    parser.add_argument("--listen", action="store_true", help="وضع الاستماع الصوتي (يا إيكو + الأمر)")
    parser.add_argument("--no-wake", action="store_true", help="بلا كلمة تنبيه: كل كلامك أمر (مع --listen)")
    parser.add_argument("--interactive", "-i", action="store_true", help="محادثة نصية سطر بسطر")
    parser.add_argument("--no-replay", action="store_true", help="تجاهل الذاكرة المحفوظة")
    parser.add_argument("--verbose", "-v", action="store_true", help="عرض تفاصيل كل خطوة")
    parser.add_argument("--stats", action="store_true", help="إحصائيات الذاكرة ثم خروج")
    parser.add_argument("--layers", action="store_true", help="حالة الطبقات الخمس ثم خروج")
    parser.add_argument("--report", type=int, nargs="?", const=7, metavar="أيام",
                        help="تقرير الأداء (افتراضياً آخر 7 أيام)")
    parser.add_argument("--pair-token", metavar="الرمز", dest="pair_token",
                        help="إقران الوكيل بتطبيق إيكو: انسخ الرمز من شاشة التطبيق ثم نفّذ هذا مرة واحدة")
    args = parser.parse_args()

    learning.init()

    # الإقران مع التطبيق (الوحدة 0): يخزن الرمز في ~/eiko/secrets.json (خارج git)
    # ثم يتحقق فوراً أن التطبيق يقبله.
    if args.pair_token:
        secrets_store.set_key("control_token", args.pair_token.strip())
        print("حُفظ رمز الإقران في: " + secrets_store.path())
        print("(الملف خارج المستودع ومدرج في .gitignore — لا يدخل git أبداً.)")
        res = phone.ping()
        if res.get("ok"):
            print("تحقق ناجح: التطبيق يقبل الرمز — الإقران مكتمل.")
        elif res.get("auth_required"):
            print("الرمز مخزن لكن التطبيق يرفضه — تأكد أنك نسخت الرمز الصحيح من الشاشة.")
        else:
            print("حُفظ الرمز لكن تطبيق إيكو غير متصل الآن — سيُستخدم تلقائياً عند التشغيل.")
        return

    if args.stats:
        print(json.dumps(learning.stats(), ensure_ascii=False, indent=2))
        return

    if args.layers:
        print("حالة طبقات إيكو:")
        for code, name, ok, why in _layer_status():
            print("  ({}) {:<28} [{}] {}".format(
                code, name, "جاهزة" if ok else "غير متاحة", why))
        return

    if args.report is not None:
        performance.report(days=args.report)
        return

    if not _wait_phone_ready():
        sys.exit(1)

    try:
        if args.listen:
            listen_mode(use_replay=not args.no_replay, verbose=args.verbose,
                        wake=not args.no_wake)
        elif args.interactive:
            interactive_mode(use_replay=not args.no_replay, verbose=args.verbose)
        elif args.task:
            run_task(args.task, use_replay=not args.no_replay, verbose=args.verbose)
        else:
            parser.print_help()
    except KeyboardInterrupt:
        print("\nتم الإيقاف.")


if __name__ == "__main__":
    main()
