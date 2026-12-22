# -*- coding: utf-8 -*-
"""
المرحلة 4 — الإدخال والإخراج الصوتي العربي عبر Termux:API.

المتطلبات (مرة واحدة فقط):
1) تثبيت تطبيق «Termux:API» من F-Droid — من الرابط:
   https://f-droid.org/packages/com.termux.api/
2) تثبيت الحزمة داخل Termux:  pkg install termux-api
3) منح تطبيق Termux:API صلاحية الميكروفون عند أول استخدام.
4) لكي يُتعرَّف على الكلام العربي: يجب أن تكون لغة لوحة المفاتيح/الإدخال في
   الهاتف عربية (التعرف يستخدم محرك جوجل للكلام بلغة الجهاز الحالية).
"""
import shutil
import subprocess


def _termux_api_available():
    return shutil.which("termux-speech-to-text") is not None


def listen_once(timeout=90):
    """
    يفتح نافذة التعرف على الكلام وينتظر حتى تتكلم، ثم يرجع النص.
    يرجع نصاً فارغاً عند الفشل أو الإلغاء.
    """
    if not _termux_api_available():
        print("تنبيه: Termux:API غير مثبت — نفّذ: pkg install termux-api")
        print("وثبّت تطبيق Termux:API من F-Droid، وامنحه صلاحية الميكروفون.")
        return ""
    try:
        out = subprocess.run(
            ["termux-speech-to-text"],
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        return (out.stdout or "").strip()
    except FileNotFoundError:
        print("تنبيه: أمر termux-speech-to-text غير موجود — pkg install termux-api")
        return ""
    except subprocess.TimeoutExpired:
        return ""
    except Exception as e:
        print("تنبيه: فشل الاستماع: {}".format(e))
        return ""


def speak(text, language="ar"):
    """ينطق الجملة عبر محرك النطق في الهاتف"""
    if not text:
        return
    if not shutil.which("termux-tts-say"):
        print("(لا يمكن النطق — pkg install termux-api) " + text)
        return
    try:
        subprocess.run(["termux-tts-say", "-l", language, text], timeout=30)
    except Exception:
        # بعض المحركات لا تدعم تحديد اللغة — نحاول بدونها
        try:
            subprocess.run(["termux-tts-say", text], timeout=30)
        except Exception:
            pass


def notify(text):
    """إشعار في شريط الإشعارات (مفيد في وضع الاستماع)"""
    if not shutil.which("termux-notification"):
        return
    try:
        subprocess.run(
            ["termux-notification", "--title", "عقل الهاتف", "--content", text],
            timeout=15,
        )
    except Exception:
        pass
