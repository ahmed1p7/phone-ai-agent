# -*- coding: utf-8 -*-
"""اختبارات بوابة الأمان وحلقة التحقق (Eiko-Dive القسم 4) — JVM/pytest."""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import safety_gate  # noqa: E402
import verify_loop  # noqa: E402


def test_risk_action_denied_without_confirm():
    res = safety_gate.gate("send", {"text": "مرحبا"})
    assert res["ok"] is False
    assert res["need_confirm"] is True


def test_risk_action_allowed_with_confirm_true():
    res = safety_gate.gate("send", {"text": "مرحبا"}, confirm_fn=lambda t, m: True)
    assert res["ok"] is True


def test_risk_action_denied_when_confirm_false():
    res = safety_gate.gate("call", {"number": "0500"}, confirm_fn=lambda t, m: False)
    assert res["ok"] is False


def test_secret_text_blocked_even_with_confirm():
    res = safety_gate.gate("type", {"text": "password: abc123"}, confirm_fn=lambda t, m: True)
    assert res["ok"] is False
    assert res["need_confirm"] is False
    assert "abc123" not in res["reason"]


def test_otp_blocked():
    res = safety_gate.gate("type", {"text": "الرمز: 482913"})
    assert res["ok"] is False


def test_normal_action_allowed():
    res = safety_gate.gate("scroll", {"direction": "down"})
    assert res["ok"] is True and res["need_confirm"] is False


def test_mask_keeps_keyword_hides_value():
    masked = safety_gate.mask_secrets("password: abc123")
    assert "abc123" not in masked and "password" in masked and "***" in masked


def test_touch_interrupt_cancels_once():
    g = safety_gate.SafetyGate()
    assert g.on_user_touch() is True
    assert g.consume_cancel() is True
    assert g.consume_cancel() is False


def test_touch_interrupt_blocks_next_action():
    g = safety_gate.SafetyGate()
    g.on_user_touch()
    res = g.check_action("scroll", {"direction": "up"})
    assert res["ok"] is False


def test_verify_step_detects_change():
    v = verify_loop.VerifyLoop()
    before = {"signature": "aa", "app": "a", "keyboard": False}
    after = {"signature": "bb", "app": "a", "keyboard": False}
    assert v.verify_step(before, after)["ok"] is True


def test_verify_step_flags_unchanged_screen():
    v = verify_loop.VerifyLoop()
    same = {"signature": "aa", "app": "a", "keyboard": False}
    assert v.verify_step(same, same)["ok"] is False


def test_verify_task_overall_result():
    v = verify_loop.VerifyLoop()
    s1 = {"signature": "1", "app": "x", "keyboard": False}
    s2 = {"signature": "2", "app": "x", "keyboard": False}
    s3 = {"signature": "3", "app": "x", "keyboard": False}
    out = v.verify_task("افتح", [s1, s2, s3])
    assert out["ok"] is True and len(out["steps"]) == 2
