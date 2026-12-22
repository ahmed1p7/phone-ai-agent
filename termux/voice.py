# -*- coding: utf-8 -*-
"""
الطبقة الصوتية لإيكو (الخطوة 7):
- الإدخال: termux-speech-to-text (محرك الهاتف — عربي).
- الإخراج: termux-tts-speak (نطق عربي).
- كلمة التنبيه: «يا إيكو» ثم الأمر — في وضع الاستماع.
- إشعار النتائج عبر termux-notification.

المتطلبات (مرة واحدة فقط):
1) تثبيت تطبيق «Termux:API» من F-Droid — من الرابط:
   https://f-droid.org/packages/com.termux.api/
2) تثبيت الحزمة داخل Termux:  pkg install termux-api
3) منح تطبيق Termux:API صلاحية الميكروفون عند أول استخدام.
4) لكي يُتعرَّف على الكلام العربي: يجب أن تكون لغة لوحة المفاتيح/الإدخال في
   الهاتف عربية (التعرف يستخدم محرك جوجل للكلام بلغة الجهاز الحالية).
"""
import re
import shutil
import subprocess

from matcher.normalize import normalize

# كلمات التنبيه (تُقارن بعد التطبيع العربي — فتشمل يا إيكو/ايكو/إيكو)
WAKE_WORDS = ("يا ايكو", "يايكو", "ايكو", "يا echo", "echo")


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


def extract_command(text):
    """
    استخراج الأمر من جملة تبدأ بكلمة التنبيه «يا إيكو».
    يرجع نص الأمر (بلا كلمة التنبيه)، أو None إن لم تبدأ بها.
    """
    if not text:
        return None
    n = normalize(text)
    for wake in WAKE_WORDS:
        wn = normalize(wake)
        if n.startswith(wn):
            cmd = n[len(wn):].strip(" ،,:")
            # أعد النص الأصلي المتبقي قدر الإمكان: قص نفس عدد الحروف من الأصل
            return cmd or None
    return None


def listen_command(timeout=90):
    """
    وضع كلمة التنبيه: يستمع مرة واحدة ويعيد الأمر فقط إذا بدأ بـ «يا إيكو».
    يرجع نص الأمر أو None.
    """
    raw = listen_once(timeout=timeout)
    if not raw:
        return None
    return extract_command(raw)


def speak(text, language="ar"):
    """ينطق الجملة عبر محرك النطق في الهاتف"""
    if not text:
        return
    if not shutil.which("termux-tts-speak"):
        print("(لا يمكن النطق — pkg install termux-api) " + text)
        return
    try:
        subprocess.run(["termux-tts-speak", "-l", language, text], timeout=30)
    except Exception:
        # بعض المحركات لا تدعم تحديد اللغة — نحاول بدونها
        try:
            subprocess.run(["termux-tts-speak", text], timeout=30)
        except Exception:
            pass


def notify(text):
    """إشعار في شريط الإشعارات (مفيد في وضع الاستماع)"""
    if not shutil.which("termux-notification"):
        return
    try:
        subprocess.run(
            ["termux-notification", "--title", "إيكو", "--content", text],
            timeout=15,
        )
    except Exception:
        pass
