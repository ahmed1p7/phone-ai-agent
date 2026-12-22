# -*- coding: utf-8 -*-
"""
وكيل «عقل الهاتف» — يربط كل الأجزاء في حلقة:
    مراقبة (قراءة الشاشة) ← تفكير (Gemini Flash) ← تنفيذ ← تحقق ← تعلم

أمثلة تشغيل:
  python agent.py "افتح إنستغرام"
  python agent.py "افتح واتساب واكتب لأحمد: كيف حالك" --verbose
  python agent.py --listen            # وضع الاستماع الصوتي المستمر
  python agent.py --interactive       # محادثة نصية سطر بسطر
  python agent.py --stats             # إحصائيات الذاكرة المحفوظة
  python agent.py --no-replay "افتح الإعدادات"   # تجاهل الذاكرة وأرسل للنموذج مباشرة
"""
import argparse
import base64
import json
import os
import sys
import time

import brain
import learning
import phone
import security
import voice

HERE = os.path.dirname(os.path.abspath(__file__))
SCREENSHOT_DIR = os.path.join(HERE, "screens")


# ================= أدوات مساعدة =================

def _wait_phone_ready():
    """التأكد أن تطبيق أندرويد والخادم متصلان قبل البدء"""
    if phone.wait_app(8):
        return True
    print("تطبيق «عقل الهاتف» غير متصل. تحقق من:")
    print("  1) تفعيل الخدمة: الإعدادات ← إمكانية الوصول ← الخدمات المثبتة ← عقل الهاتف ← تشغيل")
    print("  2) فتح تطبيق «عقل الهاتف» والتأكد أن الحالة: الخدمة تعمل")
    return False


def _apps_line():
    """سطر مختصر بقائمة التطبيقات يساعد النموذج في open_app"""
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


def _voice_confirm(question):
    """تأكيد صوتي: ينطق السؤال ويستمع لنعم/لا"""
    voice.speak("تنبيه أمني: " + question + ". قل نعم للموافقة أو لا للرفض.")
    answer = voice.listen_once() or ""
    print("   جوابك الصوتي: " + answer)
    return any(w in answer for w in ("نعم", "ايوه", "ايه", "اوكي", "أوكي", "اوك"))


# ================= المهمة الكاملة =================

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

    # (1) الذاكرة أولاً: مهمة مشابهة ناجحة تُعاد مجاناً بدون النموذج
    if use_replay:
        match, ratio = learning.find_similar(
            task, security.CONFIG.get("replay_similarity", 0.85)
        )
        if match:
            print("ذاكرة: وجدت مهمة مشابهة (تشابه {:.0%}) — «{}»".format(ratio, match["command"]))
            print("إعادة تنفيذ الخطوات المحفوظة بدون استهلاك النموذج...")
            results = learning.replay(
                match["actions"],
                lambda a, b: _execute(a, b, confirm_fn),
            )
            ok = bool(results) and all(r.get("ok") for r in results)
            summary = "أُعيد تنفيذ خطوات محفوظة" + (" بنجاح" if ok else " مع فشل إحدى الخطوات")
            print("النتيجة: " + summary)
            return {"success": ok, "summary": summary, "replayed": True}

    # (2) حلقة الذكاء الاصطناعي: مراقبة ← تفكير ← تنفيذ
    os.makedirs(SCREENSHOT_DIR, exist_ok=True)
    apps_line = _apps_line()
    executed = []
    history = []
    last_image = None
    last_app = ""
    max_steps = int(security.CONFIG.get("max_steps", 12))
    done_info = None

    for step in range(1, max_steps + 1):
        # مراقبة
        try:
            screen = phone.screen()
        except Exception as e:
            print("تعذر الاتصال بالتطبيق أثناء قراءة الشاشة: {}".format(e))
            break
        if not screen.get("ok"):
            print("تعذر قراءة الشاشة: " + str(screen.get("error")))
            break
        last_app = screen.get("app", "")

        # تفكير
        try:
            d = brain.think(
                task,
                screen,
                history="\n".join(history[-8:]),
                image_path=last_image,
                apps_line=apps_line,
            )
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
            res = _execute("screenshot", {}, confirm_fn)
            if res.get("ok") and res.get("image_base64_jpeg"):
                path = os.path.join(SCREENSHOT_DIR, "last.jpg")
                with open(path, "wb") as f:
                    f.write(base64.b64decode(res["image_base64_jpeg"]))
                last_image = path
                history.append("خطوة {}: التقطت صورة الشاشة وستُرفق في الخطوة التالية".format(step))
            else:
                history.append("خطوة {}: فشل التقاط الصورة".format(step))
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

    # (3) التحقق النهائي
    success = None
    summary = ""
    try:
        final_screen = phone.screen()
        if final_screen.get("ok"):
            last_app = final_screen.get("app", "")
            v = brain.verify(task, final_screen)
            success = v.get("success")
            summary = v.get("summary", "")
    except Exception as e:
        if verbose:
            print("تعذر التحقق النهائي: " + str(e))
    if success is None and done_info is not None:
        success = bool(done_info.get("success", False))
        summary = str(done_info.get("detail", ""))
    if success is None:
        success = False
        summary = summary or "انتهت الخطوات دون تأكيد الإنجاز"
    if not summary:
        summary = "تم التنفيذ" if success else "لم يكتمل التنفيذ"

    # (4) التعلم: نحفظ المهام الناجحة فقط
    if success and executed:
        learning.save(task, executed, True, last_app)
        print("ذاكرة: حُفظت المهمة الناجحة ({} خطوة) — ستُنفَّذ مجاناً عند طلب مشابه.".format(len(executed)))

    secs = int(time.time() - started)
    print("-" * 48)
    print("النتيجة النهائية: {} — {} ({} ثانية)".format(
        "نجاح" if success else "لم ينجح", summary, secs))
    return {"success": success, "summary": summary, "steps": executed}


# ================= وضع الاستماع الصوتي =================

def listen_mode(use_replay=True, verbose=False):
    print("وضع الاستماع الصوتي. ستفتح نافذة التعرف — تكلم بأمرك بالعربية.")
    print("للإيقاف قل كلمة: توقف (أو اضغط Ctrl+C).")
    voice.speak("عقل الهاتف جاهز. تكلم بأمرك بعد نافذة الصوت.")
    while True:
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
        description="وكيل عقل الهاتف — تحكم صوتي ونصي بالهاتف عبر الذكاء الاصطناعي"
    )
    parser.add_argument("task", nargs="?", help="المهمة نصاً مثل: افتح إنستغرام")
    parser.add_argument("--listen", action="store_true", help="وضع الاستماع الصوتي المستمر")
    parser.add_argument("--interactive", "-i", action="store_true", help="محادثة نصية سطر بسطر")
    parser.add_argument("--no-replay", action="store_true", help="تجاهل الذاكرة المحفوظة")
    parser.add_argument("--verbose", "-v", action="store_true", help="عرض تفاصيل كل خطوة")
    parser.add_argument("--stats", action="store_true", help="إحصائيات الذاكرة ثم خروج")
    args = parser.parse_args()

    learning.init()

    if args.stats:
        print(json.dumps(learning.stats(), ensure_ascii=False, indent=2))
        return

    if not _wait_phone_ready():
        sys.exit(1)

    try:
        if args.listen:
            listen_mode(use_replay=not args.no_replay, verbose=args.verbose)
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
