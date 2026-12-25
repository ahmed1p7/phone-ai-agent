# -*- coding: utf-8 -*-
"""
ذاكرة إيكو (الطبقة أ — أسرع طبقة):
- حفظ المهام الناجحة في SQLite (مع كلمات مفتاحية وإحداثيات نسبية للخطوات).
- عند ورود أمر جديد: مطابقة عبر matcher/ (تطبيع + fuzzy + embeddings اختياري)
  وإن وجدت مهمة مشابهة ≥ الحد تُعاد خطواتها فوراً بلا نموذج إطلاقاً (< 50ms).
- تتبع إحصائيات كل مهمة (مرات التشغيل/النجاح) وترقية المهام الموثوقة
  (نجاح > 95% بعد 10 مرات — عبر pattern_detector).
"""
import json
import os
import sqlite3
import time

import paths
from matcher import similarity as _sim
from matcher.normalize import normalize, keywords as _keywords

DB_PATH = paths.TASKS_DB


def _conn():
    paths.ensure_dirs()
    return sqlite3.connect(DB_PATH)


def init():
    """إنشاء جدول المهام إن لم يكن موجوداً + ترقية قواعد الإصدار الأول"""
    with _conn() as c:
        c.execute(
            """CREATE TABLE IF NOT EXISTS tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                command TEXT NOT NULL,
                keywords TEXT DEFAULT '',
                actions TEXT NOT NULL,
                success INTEGER NOT NULL,
                app TEXT DEFAULT '',
                screen_w INTEGER DEFAULT 0,
                screen_h INTEGER DEFAULT 0,
                run_count INTEGER DEFAULT 0,
                success_count INTEGER DEFAULT 0,
                trusted INTEGER DEFAULT 0,
                created REAL DEFAULT 0
            )"""
        )
        # الميزة 7 — سجل الانعكاس: فشل مهمة → سبب → إصلاح مقترح
        c.execute(
            """CREATE TABLE IF NOT EXISTS reflections (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id INTEGER,
                command TEXT DEFAULT '',
                failure_reason TEXT DEFAULT '',
                suggested_fix TEXT DEFAULT '',
                ts REAL DEFAULT 0
            )"""
        )
        # ترقية قاعدة بيانات أُنشئت بإصدار سابق من إيكو — دون فقدان أي بيانات
        for col, decl in (
            ("keywords", "TEXT DEFAULT ''"),
            ("screen_w", "INTEGER DEFAULT 0"),
            ("screen_h", "INTEGER DEFAULT 0"),
            ("run_count", "INTEGER DEFAULT 0"),
            ("success_count", "INTEGER DEFAULT 0"),
            ("trusted", "INTEGER DEFAULT 0"),
        ):
            try:
                c.execute("ALTER TABLE tasks ADD COLUMN {} {}".format(col, decl))
            except sqlite3.OperationalError:
                pass  # العمود موجود أصلاً


def _enrich_actions(actions, screen_size):
    """
    إضافة الإحداثيات النسبية (rel) لكل خطوة نقر — ليُعاد حسابها
    على أي دقة شاشة لاحقاً (fallback الموقع النسبي في executor).
    """
    w, h = (screen_size or (0, 0))
    actions = [dict(step) for step in actions]
    if w and h:
        for step in actions:
            args = step.get("args") or {}
            if step.get("action") in ("tap", "long_click") and "x" in args and "y" in args:
                step["rel"] = {
                    "rx": round(float(args["x"]) / w, 4),
                    "ry": round(float(args["y"]) / h, 4),
                }
    return actions


def save(command, actions, success, app="", screen_size=None):
    """
    حفظ/تحديث مهمة في الذاكرة.
    - إن وجدت مهمة مطابقة (تطبيع واحد): تُحدَّث إحصاءاتها وتُستبدل خطواتها عند النجاح.
    - إن كانت جديدة: تُدرج مع كلماتها المفتاحية وإحداثيات نسبية.
    """
    init()
    actions = _enrich_actions(actions, screen_size)
    n = normalize(command)
    with _conn() as c:
        row = c.execute(
            "SELECT id, run_count, success_count FROM tasks WHERE command = ?", (n,)
        ).fetchone()
        if row:
            task_id, runs, oks = row
            runs += 1
            oks += 1 if success else 0
            if success:
                c.execute(
                    "UPDATE tasks SET actions=?, success=1, app=?, run_count=?, success_count=? WHERE id=?",
                    (json.dumps(actions, ensure_ascii=False), app, runs, oks, task_id),
                )
            else:
                c.execute(
                    "UPDATE tasks SET run_count=?, success_count=? WHERE id=?",
                    (runs, oks, task_id),
                )
        else:
            c.execute(
                """INSERT INTO tasks
                   (command, keywords, actions, success, app, screen_w, screen_h,
                    run_count, success_count, trusted, created)
                   VALUES (?,?,?,?,?,?,?,?,?,?,?)""",
                (
                    command,
                    " ".join(_keywords(command)),
                    json.dumps(actions, ensure_ascii=False),
                    1 if success else 0,
                    app,
                    (screen_size or (0, 0))[0],
                    (screen_size or (0, 0))[1],
                    1,
                    1 if success else 0,
                    0,
                    time.time(),
                ),
            )


def find_similar(command, min_similarity=0.85):
    """
    البحث عن أقرب مهمة محفوظة ناجحة تشبه الأمر الجديد (الخطوة 4):
    1) تطبيع + fuzzy على النص الكامل وعلى الكلمات المفتاحية.
    2) إن وُفرت embeddings: دفعة ثانية دلالية عند ضعف المطابقة النصية.
    يرجع (المهمة أو None, نسبة التشابه).
    """
    init()
    n = normalize(command)
    if not n:
        return None, 0.0
    with _conn() as c:
        rows = c.execute(
            "SELECT id, command, actions, keywords, trusted FROM tasks WHERE success = 1 ORDER BY id DESC"
        ).fetchall()

    best, best_ratio = None, 0.0
    for row in rows:
        ratio = _sim(command, row[1])
        # مطابقة الكلمات المفتاحية: إذا تطابقت كلمات هوية المهمة فرفع الدرجة
        kws = (row[3] or "").split()
        if kws:
            cmd_kws = set(_keywords(command))
            hit = cmd_kws & set(kws)
            if hit:
                kw_ratio = len(hit) / max(1, len(set(kws)))
                ratio = max(ratio, 0.5 + 0.5 * kw_ratio)
        if ratio > best_ratio:
            best_ratio = ratio
            best = {
                "id": row[0],
                "command": row[1],
                "actions": json.loads(row[2]),
                "keywords": kws,
                "trusted": bool(row[4]),
            }

    # دفعة دلالية اختيارية إن كانت المطابقة النصية دون الحد وembeddings متاحة
    if best is None or best_ratio < min_similarity:
        try:
            from matcher import embeddings
            if embeddings.available() and rows:
                scores = embeddings.similarity(command, [r[1] for r in rows])
                if scores:
                    import math
                    top = max(range(len(scores)), key=lambda i: scores[i])
                    semantic = float(scores[top])
                    if semantic >= min_similarity and semantic > best_ratio:
                        row = rows[top]
                        best = {
                            "id": row[0],
                            "command": row[1],
                            "actions": json.loads(row[2]),
                            "keywords": (row[3] or "").split(),
                            "trusted": bool(row[4]),
                        }
                        best_ratio = max(best_ratio, semantic)
        except Exception:
            pass  # الـ embeddings لا تعطل المطابقة أبداً

    if best is not None and best_ratio >= min_similarity:
        return best, best_ratio
    return None, best_ratio


def record_run(task_id, ok):
    """تسجيل محاولة إعادة تشغيل مهمة محفوظة (لحساب نسبة النجاح والموثوقية)"""
    with _conn() as c:
        c.execute(
            "UPDATE tasks SET run_count = run_count + 1, success_count = success_count + ? WHERE id = ?",
            (1 if ok else 0, task_id),
        )


def mark_trusted_if_eligible(task_id, min_runs=10, min_rate=0.95):
    """
    ترقية المهمة إلى «موثوقة» إذا: نجاح > 95% بعد 10 مرات (الخطوة 6).
    يرجع True إذا رُقّيت الآن.
    """
    with _conn() as c:
        row = c.execute(
            "SELECT run_count, success_count, trusted FROM tasks WHERE id = ?", (task_id,)
        ).fetchone()
        if not row:
            return False
        runs, oks, trusted = row
        if not trusted and runs >= min_runs and oks / max(1, runs) > min_rate:
            c.execute("UPDATE tasks SET trusted = 1 WHERE id = ?", (task_id,))
            return True
    return False


def add_reflection(command, failure_reason, suggested_fix=""):
    """
    الميزة 7 — سجل انعكاس بعد فشل: سبب الفشل والإصلاح المقترح، مع ربط
    مهمة موجودة بمعرفها إن وُجدت (وإلا الأمر وحده كي تُسترجع بالمشابهة).
    """
    init()
    n = normalize(command)
    if not n:
        return False
    with _conn() as c:
        row = c.execute("SELECT id FROM tasks WHERE command = ?", (n,)).fetchone()
        c.execute(
            "INSERT INTO reflections (task_id, command, failure_reason, suggested_fix, ts) "
            "VALUES (?,?,?,?,?)",
            (row[0] if row else None, n,
             str(failure_reason or "")[:500], str(suggested_fix or "")[:500],
             time.time()))
    return True


def get_reflection_suggestions(command, min_similarity=0.75, limit=3):
    """
    الميزة 7 — استرجاع دروس الفشل لأمر مشابه (تُعرض وتُمرّر للتخطيط قبل
    البدء): آخر 200 انعكاس، مشابهة نصية بالكلمات المفتاحية أو التطابق.
    """
    init()
    n = normalize(command)
    if not n:
        return []
    with _conn() as c:
        rows = c.execute(
            "SELECT command, failure_reason, suggested_fix FROM reflections "
            "ORDER BY id DESC LIMIT 200").fetchall()
    out = []
    for cmd, reason, fix in rows:
        sim = _sim(n, cmd)
        if sim < min_similarity and n not in cmd and cmd not in n:
            continue
        piece = "فشل سابق مشابه: {}".format(reason or "سبب غير مسجل")
        if fix:
            piece += " — جرّب: {}".format(fix)
        out.append(piece)
        if len(out) >= max(1, int(limit)):
            break
    return out


def reflections_count():
    """عدد الانعكاسات المسجلة (يُعرض في --stats)"""
    init()
    with _conn() as c:
        return c.execute("SELECT COUNT(*) FROM reflections").fetchone()[0]


def set_trusted(command, trusted=True):
    """تعيين حالة الثقة يدوياً (يستخدمها intensive_trainer بعد التدريب المكثف)"""
    init()
    n = normalize(command)
    with _conn() as c:
        c.execute("UPDATE tasks SET trusted = ? WHERE command = ?", (1 if trusted else 0, n))


def stats():
    """إحصائيات الذاكرة — تُعرض بـ: python eiko.py --stats"""
    init()
    with _conn() as c:
        total = c.execute("SELECT COUNT(*) FROM tasks").fetchone()[0]
        ok = c.execute("SELECT COUNT(*) FROM tasks WHERE success=1").fetchone()[0]
        trusted = c.execute("SELECT COUNT(*) FROM tasks WHERE trusted=1").fetchone()[0]
        reflections = c.execute("SELECT COUNT(*) FROM reflections").fetchone()[0]
        apps = c.execute(
            "SELECT app, COUNT(*) FROM tasks WHERE success=1 GROUP BY app ORDER BY 2 DESC LIMIT 10"
        ).fetchall()
    return {
        "total": total,
        "successful": ok,
        "trusted": trusted,
        # الميزة 7 — دروس الفشل المسجلة
        "reflections": reflections,
        "top_apps": [{"app": a, "count": n} for a, n in apps],
    }
