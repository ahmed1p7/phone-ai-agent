# -*- coding: utf-8 -*-
"""
Eiko-Dive القسم 4 — بوابة الأمان (safety_gate):

    يفرض قبل أي إجراء حساس (إرسال/دفع/حذف/مكالمة):
      1) تأكيد المستخدم عبر شريحة المخاطر في التطبيق (POST /ui/risk على
         127.0.0.1:8080 بترويسة X-Eiko-Token) — رفض افتراضي عند الفشل.
      2) حظر كلمات المرور وOTP/PIN/CVV نهائياً — لا تُقرأ ولا تُكتب ولا
         تظهر في أي سجل، ولا يفتحها التأكيد.
      3) إلغاء الأتمتة عند أي لمس يدوي للشاشة (Touch Interrupt) — العلم
         يأتي من التطبيق عبر /dive/state (touch_interrupt).

    كل شيء محلي: لا يوجد أي طلب خارج 127.0.0.1، ولا يُطبع السر مطلقاً.
"""
import json
import os
import re
import urllib.request

# الأفعال الحساسة التي تستوجب تأكيد المستخدم قبل التنفيذ
RISK_ACTIONS = {
    "send", "message", "sms", "call", "dial", "pay", "buy", "purchase",
    "transfer", "delete", "remove", "format", "post", "share", "upload",
}

# أنماط كشف الأسرار: كلمات مرور وOTP/PIN/CVV (عربي + إنجليزي، بأرقام عربية غربية)
SECRET_PATTERNS = [
    re.compile(r"(?i)(password|passwd|pwd)\s*[:=]?\s*(?P<val>\S+)"),
    re.compile(r"(كلمة\s*المرور|الرقم\s*السري|رمز\s*التحقق)\s*[:=]?\s*(?P<val>\S+)"),
    re.compile(r"(?i)\b(otp|pin|cvv|cvc)\b\s*[:=]?\s*(?P<val>\S+)"),
    re.compile(r"\b(?P<val>\d{6})\b"),                     # رمز تحقق من 6 أرقام
    re.compile(r"\b(?P<val>\d{3,4})\b\s*(?=(otp|pin|cvv|رمز|رقم))", re.I),
]

_CONFIRM_DEFAULT = [
    "حذف", "احذف", "امسح", "إلغاء", "إرسال", "ارسال", "ارسل", "ابعث", "ابعت",
    "رسالة", "اتصل", "اتصال", "كلم", "مكالمة", "تحويل", "دفع", "ادفع", "شراء",
    "شحن", "رصيد", "كلمة المرور", "الرقم السري",
    "send", "text", "message", "call", "dial", "pay", "buy", "transfer",
    "delete", "remove",
]


def _normalize(text):
    """توحيد بسيط: إزالة التشكيل وتوحيد الألف/الياء/التاء المربوطة"""
    if not text:
        return ""
    out = []
    for ch in text:
        if ch in "\u064b\u064c\u064d\u064e\u064f\u0650\u0651\u0652\u0640":
            continue
        out.append({"أ": "ا", "إ": "ا", "آ": "ا", "ٱ": "ا", "ى": "ي", "ة": "ه"}.get(ch, ch))
    return "".join(out)


def is_secret_text(text):
    """هل يحتوي النص على سر (كلمة مرور / OTP / PIN / CVV)؟"""
    if not text:
        return False
    for pat in SECRET_PATTERNS:
        if pat.search(text) or pat.search(_normalize(str(text))):
            return True
    return False


def mask_secrets(text):
    """يحجب الأسرار في النص قبل أي تسجيل أو عرض — يبقى اسم الحقل فقط"""
    if not text:
        return text
    result = str(text)
    for pat in SECRET_PATTERNS:
        m = pat.search(result) or pat.search(_normalize(result))
        if m and m.groupdict().get("val"):
            result = result.replace(m.group("val"), "***")
    return result


def _confirm_local(title, message, timeout_ms=10000):
    """تأكيد عبر شريحة المخاطر في التطبيق — 127.0.0.1 فقط، لا شبكة خارجية"""
    try:
        token = os.environ.get("EIKO_TOKEN", "")
        req = urllib.request.Request(
            "http://127.0.0.1:8080/ui/risk",
            data=json.dumps({"title": title, "message": message,
                             "timeout_ms": timeout_ms}).encode("utf-8"),
            headers={"Content-Type": "application/json; charset=utf-8",
                     "X-Eiko-Token": token}, method="POST")
        with urllib.request.urlopen(req, timeout=(timeout_ms / 1000.0) + 2) as resp:
            return bool(json.loads(resp.read().decode("utf-8")).get("allowed"))
    except Exception:
        return False  # رفض افتراضي — لا إجراء حساس بلا تأكيد صريح


def gate(action, args=None, screen=None, confirm_fn=None):
    """بوابة قرار واحدة: نقي {ok, reason, need_confirm, action}"""
    args = args or {}
    texts = [str(v) for v in (args.values() if isinstance(args, dict) else [args])
             if isinstance(v, (str, int, float))]

    # 1) أسرار = حظر قاطع لا يفتحه أي تأكيد
    for t in texts:
        if is_secret_text(t):
            return {"ok": False,
                    "reason": "محتوى حساس محجوب: " + mask_secrets(str(t))[:80],
                    "need_confirm": False, "action": action}

    # 2) فعل حساس أو كلمة تأكيد → تأكيد المستخدم
    lowered = _normalize(" ".join(texts))
    confirm_words = _CONFIRM_DEFAULT
    needs = (str(action).lower() in RISK_ACTIONS) or \
            any(_normalize(w) in lowered for w in confirm_words)
    if not needs:
        return {"ok": True, "reason": "", "need_confirm": False, "action": action}

    fn = confirm_fn or _confirm_local
    allowed = False
    try:
        allowed = bool(fn("تأكيد إجراء حساس", "{} — أتأكد قبل التنفيذ؟".format(action)))
    except Exception:
        allowed = False
    return {"ok": allowed, "reason": "" if allowed else "لم يؤكد المستخدم",
            "need_confirm": True, "action": action}


class SafetyGate(object):
    """نسخة كائنية مع علم مقاطعة اللمس اليدوي"""

    def __init__(self, confirm_fn=None):
        self.confirm_fn = confirm_fn
        self._cancelled = False

    def on_user_touch(self):
        """لمس يدوي أثناء مهمة → إلغاء الأتمتة عند أقرب خطوة"""
        self._cancelled = True
        return True

    def consume_cancel(self):
        """يقرأ علم الإلغاء مرة واحدة ثم يعيد ضبطه"""
        was = self._cancelled
        self._cancelled = False
        return was

    def check_action(self, action, args=None, screen=None):
        if self.consume_cancel():
            return {"ok": False, "reason": "لمس يدوي — أُلغيت الأتمتة",
                    "need_confirm": False, "action": action}
        return gate(action, args, screen, confirm_fn=self.confirm_fn)
