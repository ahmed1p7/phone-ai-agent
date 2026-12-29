# -*- coding: utf-8 -*-
"""
Eiko-Dive القسم 5 — حلقة الصوت (وضع Termux المستقل):

    كلمة تنبيه «يا إيكو» (محلية) → الأمر (ASR محلي: vosk/whisper/termux)
    → dive_agent.run_task (القلب المحلي) → نطق الملخص (TTS الهاتف)

تنسيق الميكروفون (أصل مشكلة السماع القديمة):
    قبل كل استماع نوقف استماع التطبيق مؤقتاً (POST /wake pause) وبعد
    انتهاء النطق نعيده (resume) — فلا يتنافس Termux والتطبيق على الميكروفون
    أبداً، ولا تضيع نافذة استماع.

الحالة المعتادة (الأفضل): استماع التطبيق المستمر v4 (WakeWordService)
يعمل ويجلب الأوامر إلى وكيل Termux الدائم عبر /wake-command — فيصل
الأمر إلى نفس القلب (dive_agent) من _on_command — وbarge-in يتم على
مستوى التطبيق (AEC + تهدئة صدى ثانيتين بعد كل تسليم).
voice_loop هذا هو وضع الاحتياط/PTT عند إيقاف استماع التطبيق أو تشخيصه.

كلمات إنهاء الجلسة: توقف/خروج/إنهاء — وكلمة «اسكت» توقف النطق فوراً
(barbe-in من جهة Termux).
"""
import subprocess

import voice
import phone

import dive_agent

# كلمات إسكات النطق الجاري (barge-in من جهة Termux)
BARGE_WORDS = ("اسكت", "اسكت!", "صمت", "سكت", "هذا يكفي")

# عملية النطق الجارية — تُقتل عند البارَج-إن
_speaking = None


def speak(text, language="ar"):
    """نطق خلفي قابل للإيقاف (Popen بدل run) — إسكاته بكلمة اسكت"""
    global _speaking
    if not text:
        return
    if not _tts_available():
        print(text)
        return
    try:
        _speaking = subprocess.Popen(
            ["termux-tts-speak", "-l", language, text],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            stdin=subprocess.DEVNULL)
        _speaking.wait(timeout=60)
    except Exception:
        pass
    finally:
        _speaking = None


def stop_speaking():
    """إيقاف النطق فوراً (barge-in) — أفضل جهد"""
    global _speaking
    proc = _speaking
    if proc is not None:
        try:
            proc.terminate()
        except Exception:
            pass
        _speaking = None


def _tts_available():
    import shutil
    return shutil.which("termux-tts-speak") is not None


def run_command(text, speak_it=True, notify_it=True):
    """
    تنفيذ أمر صوتي/نصي عبر القلب (dive_agent) ثم نطق الملخص.
    يرجع dict النتيجة (success/summary/steps).
    """
    result = dive_agent.run_task(text, speak_summary=False)
    summary = result.get("summary") or ""
    print((u"✓ " if result.get("success") else u"✗ ") + summary)
    if speak_it:
        speak(summary)
    if notify_it:
        voice.notify(u"إيكو: " + summary)
    dive_agent.write_log(text, result)
    return result


def _handle(text):
    """معالج أمر واحد داخل حلقة الاستماع — يرجع False لإيقاف الحلقة"""
    if any(w in text for w in BARGE_WORDS):
        stop_speaking()
        print("أُسكِت النطق.")
        return None
    if any(w in text for w in voice.STOP_WORDS):
        return False
    run_command(text)
    return None


def voice_loop(wake=True, cooldown_base=None, cooldown_cap=None):
    """
    حلقة الصوت الكاملة في Termux:
    1. حرر الميكروفون من التطبيق مؤقتاً (pause) إن كان يستمع
    2. حلقة الاستماع الموجودة (voice.listen_loop): كلمة تنبيه → أمر → تنفيذ
    3. عند الخروج: أعِد استماع التطبيق (resume) إن كان مفعلاً

    يرجع عدد الأوامر المنفذة.
    """
    paused_app = False
    try:
        # تنسيق الميكروفون: التطبيق يستمع → أوقفه مؤقتاً لجلسة Termux هذه
        try:
            st = phone.wake_status()
            if st.get("ok") and st.get("active"):
                res = phone.wake_control("pause")
                paused_app = bool(res.get("ok"))
                if paused_app:
                    print("أُوقف استماع التطبيق مؤقتاً — الميكروفيروفن لـ Termux الآن.")
        except Exception:
            pass
        return voice.listen_loop(wake=wake, handle_command=_handle,
                                cooldown_base=cooldown_base,
                                cooldown_cap=cooldown_cap)
    finally:
        if paused_app:
            try:
                phone.wake_control("resume")
                print("أُعيد استماع التطبيق — انتهت جلسة صوت Termux.")
            except Exception:
                pass


def main():
    """تشغيل مباشر: python voice_loop.py [--no-wake]"""
    import argparse
    parser = argparse.ArgumentParser(
        description=u"حلقة الصوت المحلية الكاملة لإيكو دايف (ya eiko → أمر → تنفيذ → نطق)")
    parser.add_argument("--no-wake", action="store_true",
                        help=u"بلا كلمة تنبيه: كل كلامك أمر (تجريب قصير)")
    args = parser.parse_args()
    print(u"إيكو دايف — قل: «يا إيكو» ثم أمرك. للإيقاف: «توقف».")
    executed = voice_loop(wake=not args.no_wake)
    print(u"انتهت الجلسة — نُفذ {} أمراً.".format(executed))


if __name__ == "__main__":
    main()
