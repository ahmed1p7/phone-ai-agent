# -*- coding: utf-8 -*-
"""
Eiko-Dive القسم 4 — كاشف استقرار الشاشة (settle detection):

بدل sleep ثابت بعد كل إجراء (بطيء أو خاطئ الزمن)، نراقب بصمة الشاشة:
  - إذا بقيت البصمة نفسها مدة stable_ms (افتراضياً 300ms) → الشاشة استقرت.
  - إذا استمر التغيّر أكثر من timeout_ms (3 ثوانٍ) → مهلة: نعيد المحاولة
    أو نعتبر الخطوة عالقة (dive_agent يرصد stuck عبر مقارنة البصمة بنفسه).

نفس أسلوب PhoneDive «event-driven settle» لكن بمصدر واحد محلي:
بصمة SHA-256 من شجرة العناصر (ScreenTreeExtractor في التطبيق أو احتياط
screen_reader) — لا صور ولا شبكة.

المدة القصوى للانتظار محدودة دوماً بـ timeout_ms فلا تتعطل الحلقة أبداً.
"""
import json
import os
import time

import screen_reader


def _dive_cfg():
    here = os.path.dirname(os.path.abspath(__file__))
    try:
        with open(os.path.join(here, "config.json"), "r", encoding="utf-8") as f:
            d = json.load(f).get("dive") or {}
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def _cfg_get(key, default):
    try:
        value = _dive_cfg().get(key)
        if value is None:
            return default
        return type(default)(value)
    except Exception:
        return default


def wait_for_settle(from_signature=None, timeout_ms=None, stable_ms=None,
                    poll_ms=None, capture_fn=None):
    """
    انتظار استقرار الشاشة — يرجع:
      {"settled": bool,        مستقرة؟ (بصمة ثابتة ≥ stable_ms)
       "timeout": bool,        انتهت المهلة قبل الاستقرار؟
       "changed": bool,        تغيّرت الشاشة عن from_signature؟ (أثر الإجراء)
       "signature": str,      آخر بصمة
       "elapsed_ms": int}

    capture_fn قابلة للحقن للاختبار (الافتراضي screen_reader.capture).
    """
    timeout_ms = timeout_ms if timeout_ms is not None else _cfg_get("settle_timeout_ms", 3000)
    stable_ms = stable_ms if stable_ms is not None else _cfg_get("settle_stable_ms", 300)
    poll_ms = poll_ms if poll_ms is not None else _cfg_get("settle_poll_ms", 250)
    capture = capture_fn or screen_reader.capture

    deadline = time.monotonic() + max(1, int(timeout_ms)) / 1000.0
    stable_target = max(1, int(stable_ms)) / 1000.0
    poll_s = max(0.02, int(poll_ms) / 1000.0)

    last_sig = from_signature
    stable_since = None
    changed = False

    while True:
        screen = capture()
        sig = screen.get("signature") if isinstance(screen, dict) else None
        now = time.monotonic()

        if last_sig is None:
            last_sig = sig
            stable_since = now
        elif sig != last_sig:
            changed = True
            last_sig = sig
            stable_since = now          # عدّاد الثبات يبدأ من التغيّر الأخير
        elif stable_since is None:
            stable_since = now

        if stable_since is not None and (now - stable_since) >= stable_target:
            return {"settled": True, "timeout": False, "changed": changed,
                    "signature": last_sig, "elapsed_ms": int((now - deadline + timeout_ms / 1000.0) * 1000)}

        if now >= deadline:
            return {"settled": False, "timeout": True, "changed": changed,
                    "signature": last_sig,
                    "elapsed_ms": int(timeout_ms)}

        time.sleep(poll_s)


def changed_after(before_signature, timeout_ms=None, capture_fn=None):
    """
    هل تغيّرت الشاشة خلال مهلة قصيرة عن بصمة سابقة؟ — يُستخدم لتقييم أثر
    الإجراء قبل الانتظار الكامل (فشل النقر مثلاً: لا تغيّر أبداً).
    """
    info = wait_for_settle(from_signature=before_signature,
                           timeout_ms=timeout_ms, capture_fn=capture_fn)
    return info.get("changed", False), info
