# -*- coding: utf-8 -*-
"""
التنفيذ بالعناصر (الخطوة 5) — قلب سرعة إيكو:
1) ابحث عن العنصر بالاسم/النص في شجرة الشاشة الحالية أولاً (الأدق).
2) الموقع النسبي (rel: نسبة الإحداثي من عرض/ارتفاع الشاشة) كـ fallback —
   يعمل حتى لو تغيّرت دقة الشاشة أو انزاح الواجهة قليلاً.
3) تحقق من نجاح كل خطوة: هل تغيّرت الشاشة / ظهر النص المتوقع بعدها.

لا يلتقط لقطة شاشة إطلاقاً — الشجرة كافية هنا (قاعدة السرعة رقم 1).
"""
import time

from matcher import normalize
from matcher.fuzzy import similarity

# الحد الأدنى لاعتبار نص العنصر مطابقاً للاستعلام
_NODE_MATCH_MIN = 0.55


def _tree_nodes(screen):
    """قائمة عناصر الشجرة من أي صيغة (ui_tree المختصرة أو nodes الكاملة)"""
    if not screen:
        return []
    return screen.get("ui_tree") or screen.get("nodes") or []


def find_node(screen, query, min_score=_NODE_MATCH_MIN):
    """
    البحث في شجرة الشاشة عن عنصر نصه/وصفه/معرّفه يشبه الاستعلام.
    يرجع dict العنصر (فيه id والمركز c) أو None.
    الأفضلية: تطابق تام ثم احتواء ثم أعلى تشابه fuzzy.
    """
    if not query:
        return None
    nq = normalize(query)
    if not nq:
        return None
    best, best_score = None, 0.0
    for node in _tree_nodes(screen):
        for key in ("text", "desc", "res"):
            raw = node.get(key) or ""
            if not raw:
                continue
            nraw = normalize(raw)
            score = 0.0
            if nraw == nq:
                score = 1.0
            elif nq in nraw:
                score = 0.9
            else:
                score = similarity(query, raw)
            if score > best_score:
                best_score = score
                best = node
    return best if best_score >= min_score else None


def screen_texts(screen):
    """مجموعة نصوص الشاشة الحالية (للتحقق من تغيّر الشاشة)"""
    texts = set()
    for node in _tree_nodes(screen):
        for key in ("text", "desc"):
            t = node.get(key)
            if t:
                texts.add(normalize(t))
        if node.get("id") is not None:
            texts.add("id:{}".format(node.get("id")))
    return texts


def resolve_step(step, screen):
    """
    حل خطوة إلى (action, args) جاهزة للتنفيذ:
    - find_and_click: نبحث النص في الشجرة الحالية أولاً → click_node بالمعرف.
    - tap/long_click: نستخدم rel (الموقع النسبي) إن وجد → إحداثيات حالية.
    يرجع (None, None) إن تعذر الحل.
    """
    action = step.get("action", "")
    args = dict(step.get("args") or {})
    tree = _tree_nodes(screen)

    if action in ("find_and_click", "click_node"):
        query = args.get("text") or args.get("desc") or ""
        if action == "click_node" and args.get("id") is not None and any(
                n.get("id") == args.get("id") for n in tree):
            return "click_node", args
        node = find_node(screen, query)
        if node and node.get("id") is not None:
            return "click_node", {"id": node["id"]}
        return None, None  # النص غير موجود في الشجرة الحالية

    if action in ("tap", "long_click"):
        rel = step.get("rel")
        if rel and screen.get("size"):
            w, h = screen["size"]
            try:
                return action, {
                    "x": int(float(rel["rx"]) * w),
                    "y": int(float(rel["ry"]) * h),
                }
            except Exception:
                pass
        return action, args

    return action, args


def verify_step(before_screen, after_screen, expect=None):
    """
    التحقق من نجاح خطوة (بلا أي صورة — من الشجرتين فقط):
    - إن كان للخطوة نص متوقع بعدها: هل ظهر في الشاشة الجديدة؟
    - وإلا: هل تغيّرت الشاشة (نصوص/عناصر)؟
    """
    if expect:
        node = find_node(after_screen, expect, min_score=0.55)
        if node is not None:
            return True
    return screen_texts(before_screen) != screen_texts(after_screen)


def run_steps(steps, do_fn, screen_fn, delay_between=0.3, verbose=False):
    """
    تنفيذ قائمة خطوات مع التحقق من كل خطوة (المسار العام للطبقتين أ و ب).
    - do_fn(action, args) → dict نتيجة التنفيذ من التطبيق.
    - screen_fn() → شجرة الشاشة الحالية.
    يرجع (نجاح_كلي, الخطوات_المنفذة, أسباب_الفشل).
    """
    executed = []
    failures = []
    for i, step in enumerate(steps):
        action = step.get("action", "")
        wait_after = step.get("wait_after", 0)

        before = None
        try:
            before = screen_fn()
        except Exception:
            pass

        r_action, r_args = resolve_step(step, before or {})
        if r_action is None:
            failures.append("خطوة {}: لم يُوجد العنصر «{}» في الشجرة".format(
                i + 1, step.get("args", {}).get("text", "")))
            break

        if r_action == "screenshot":
            # مسموحة فقط لأن المستخدم طلبها صراحة في planner
            res = do_fn(r_action, r_args)
            executed.append({"action": r_action, "args": r_args})
            if not res.get("ok"):
                failures.append("خطوة {}: فشل الالتقاط: {}".format(i + 1, res.get("error")))
            continue

        res = do_fn(r_action, r_args)
        executed.append({"action": r_action, "args": r_args})
        if not res.get("ok"):
            failures.append("خطوة {}: فشل تنفيذ {} — {}".format(
                i + 1, r_action, res.get("error", "")))
            break

        if wait_after:
            time.sleep(min(wait_after / 1000.0, 2.0))

        # تحقق الخطوة: الشاشة الجديدة
        try:
            after = screen_fn()
        except Exception:
            after = None
        verified = False
        if before is not None and after is not None:
            try:
                verified = verify_step(before, after, step.get("expect_next"))
            except Exception:
                verified = False
        executed[-1]["verified"] = bool(verified)
        if verbose:
            print("    [خطوة {}] {} {} → {} {}".format(
                i + 1, r_action, r_args,
                "نجاح" if res.get("ok") else "فشل",
                "(مُتحقق)" if verified else "(غير مُتحقق)"))
        if delay_between:
            time.sleep(delay_between)

    ok = not failures
    return ok, executed, failures


def run_saved(task, do_fn, screen_fn, verbose=False):
    """
    إعادة مهمة محفوظة (الطبقة أ — يجب أن تكون فورية):
    كل خطوة تُحل نصياً أولاً ثم بالموقع النسبي — مع تحقق كل خطوة.
    يرجع (نجاح, الخطوات المنفذة, أسباب الفشل).
    """
    return run_steps(task.get("actions", []), do_fn, screen_fn,
                     delay_between=0.2, verbose=verbose)
