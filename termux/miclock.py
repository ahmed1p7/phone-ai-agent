# -*- coding: utf-8 -*-
"""
miclock — مالك الميكروفون الوحيد بين تطبيق إيكو والوكيل (Termux).

المشكلة الحقيقية: الميكروفون جهاز واحد. عندما يمسكه تطبيق إيكو
(الاستماع المستمر بلا كلمة تنبيه) ويستدعي الوكيل termux-speech-to-text
في الوقت نفسه → تنازع وصف واحد يفشل أو يسمع نصف الجملة.

القاعدة هنا (قابل قفل واحد واضح):
- المالك إما «التطبيق» (app) أو «الوكيل» (termux) — لا الاثنان معاً.
- عند بدء جلسة صوتية في Termux (--listen) يطلب الوكيل من التطبيق إيقاف
  خدمة كلمة التنبيه مؤقتاً (POST /wake {"action":"pause"}) وعند الخروج
  يستعيدها (resume) — تلقائياً، بلا تدخل يدوي.
- قبل أي استدعاء لـ termux-speech-to-text يفحص الوكيل: هل التطبيق في
  وضع الاستماع المستمر؟ إن كان كذلك يرفض النداء برسالة عربية واضحة
  بدل التنازع على الميكروفون (صوتك يصل للوكيل أصلاً من التطبيق).

كل الاتصال محلي على 127.0.0.1 عبر phone.py — لا حالة عالمية خارج الجهاز.
"""
import contextlib
import os

import phone

# ملف علم داخل مجلد بيانات الوكيل: هل جلسة Termux الصوتية جارية الآن؟
# (يقرؤه /status فيخبر التطبيق أن الميكروفون «مأخوذ» من هذه الجهة.)
_SESSION_FLAG = os.path.join(
    os.path.dirname(os.path.abspath(__file__)), ".termux_voice_session")


@contextlib.contextmanager
def termux_voice_session(log=None):
    """
    جلسة صوتية في Termux: أثناءها التطبيق يكفّ عن الاستماع (إن كان
    يستمع باستمرار) ونعيد تشغيله كما كان عند الخروج — مهما حدث.
    """
    paused_app = False
    try:
        if app_owns_mic():
            res = phone.wake_control("pause")
            paused_app = bool(res.get("ok"))
            if paused_app and log:
                log("الميكروفون: أُوقفت خدمة استماع التطبيق مؤقتاً لهذه الجلسة")
        elif log:
            log("الميكروفون: التطبيق لا يستمع — الجلسة الصوتية لنا")
        touch_session_flag(True)
        yield
    finally:
        touch_session_flag(False)
        if paused_app:
            try:
                phone.wake_control("resume")
                if log:
                    log("الميكروفون: استُعيدت خدمة استماع التطبيق")
            except Exception:
                pass


def touch_session_flag(active):
    """علامة جلسة صوتية جارية (يقرؤها /status للعرض على التطبيق)."""
    try:
        if active:
            with open(_SESSION_FLAG, "w", encoding="utf-8") as f:
                f.write("1")
        else:
            if os.path.exists(_SESSION_FLAG):
                os.remove(_SESSION_FLAG)
    except Exception:
        pass


def termux_session_active():
    """هل جلسة Termux الصوتية جارية الآن؟ (قراءة العلم فقط)."""
    try:
        return os.path.exists(_SESSION_FLAG)
    except Exception:
        return False


def app_owns_mic():
    """
    هل التطبيق يملك الميكروفون الآن (الاستماع المستمر مشغّل فعلاً)؟
    فشل الاتصال بالتطبيق → False (لا نمنع أنفسنا بلا دليل).
    """
    try:
        res = phone.wake_status()
        return bool(res.get("ok")) and bool(res.get("running")) and \
            bool(res.get("continuous"))
    except Exception:
        return False


def owner():
    """
    من يملك الميكروفون الآن؟ "termux" | "app" | None (لا أحد).
    تُعرض في /status و eiko status ليعرف التطبيق حالته قبل طلب الميكروفون.
    """
    if termux_session_active():
        return "termux"
    if app_owns_mic():
        return "app"
    return None


def mic_status():
    """قاموس الحالة الكامل للميكروفون (لـ /status و eiko status)."""
    own = owner()
    return {
        "mic_owner": own,
        "termux_session": termux_session_active(),
        "app_continuous": app_owns_mic(),
    }
