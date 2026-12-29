# -*- coding: utf-8 -*-
"""
Eiko-Dive القسم 4 — حلقة التحقق (verify_loop):

    بعد كل خطوة: هل تغيّرت بصمة الشاشة فعلتاً؟ وهل ظهر ما توقعناه؟
    الشاشة التي لم تتغير = الخطوة لم تُنفَّذ → إعادة محاولة واحدة ثم فشل
    صريح بدل الاستمرار في نفس الشاشة إلى الأبد.
    نقية بالكامل (قواميس فقط) فتُختبر بلا جهاز.
"""
import json


class VerifyLoop(object):
    def __init__(self, screen_reader=None, max_retries=1, settle_fn=None):
        self.screen_reader = screen_reader
        self.max_retries = max_retries
        self.settle_fn = settle_fn

    def verify_step(self, before, after, expect=None):
        """قارن شاشتين: التغيّر الفعلي إلزامي، وexpect شرط إضافي اختياري"""
        sig_before = before.get("signature") or str(before.get("app")) + str(before.get("keyboard"))
        sig_after = after.get("signature") or str(after.get("app")) + str(after.get("keyboard"))
        changed = sig_before != sig_after
        reason = ""
        ok = changed
        if not changed:
            reason = "الشاشة لم تتغير بعد الخطوة — يُعاد المحاولة"
        if ok and expect:
            hay = json.dumps(after, ensure_ascii=False).lower()
            if str(expect).lower() not in hay:
                ok = False
                reason = "لم يظهر المتوقع على الشاشة: " + str(expect)[:60]
        return {"ok": ok, "changed": changed, "reason": reason}

    def verify_task(self, instruction, screens, expects=None):
        """يمشي على تسلسل الشاشات ويعيد النتيجة الإجمالية مع تفاصيل الخطوات"""
        steps = []
        ok_all = True
        for i in range(1, len(screens)):
            expect = (expects or {}).get(i)
            res = self.verify_step(screens[i - 1], screens[i], expect=expect)
            steps.append({"step": i, "ok": res["ok"], "reason": res["reason"]})
            if not res["ok"]:
                ok_all = False
        return {"ok": ok_all, "instruction": instruction,
                "reason": "" if ok_all else "فشل التحقق في خطوة أو أكثر",
                "steps": steps}
