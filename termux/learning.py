# -*- coding: utf-8 -*-
"""
المرحلة 3 — التعلم:
حفظ المهام الناجحة في قاعدة SQLite، وعند ورود أمر جديد مشابه (مطابقة تقريبية
للنص العربي) يُعاد تنفيذ خطواتها المحفوظة فوراً بدون استهلاك النموذج إطلاقاً.
"""
import difflib
import json
import os
import re
import sqlite3
import time

HERE = os.path.dirname(os.path.abspath(__file__))
DB_PATH = os.path.join(HERE, "tasks.db")


def _conn():
    return sqlite3.connect(DB_PATH)


def init():
    """إنشاء جدول المهام إن لم يكن موجوداً"""
    with _conn() as c:
        c.execute(
            """CREATE TABLE IF NOT EXISTS tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                command TEXT NOT NULL,
                actions TEXT NOT NULL,
                success INTEGER NOT NULL,
                app TEXT DEFAULT '',
                created REAL DEFAULT 0
            )"""
        )


def normalize(text):
    """توحيد النص العربي/الإنجليزي قبل المقارنة (إزالة التشكيل وتوحيد الهمزات)"""
    t = (text or "").lower().strip()
    t = re.sub(r"[\u064B-\u0652\u0640]", "", t)  # التشكيل والتطويل
    t = re.sub("[أإآ]", "ا", t)
    t = t.replace("ة", "ه").replace("ى", "ي")
    t = re.sub(r"\s+", " ", t)
    return t


def save(command, actions, success, app=""):
    """حفظ مهمة (أوامرها المنفذة) في الذاكرة"""
    init()
    with _conn() as c:
        c.execute(
            "INSERT INTO tasks(command, actions, success, app, created) VALUES (?,?,?,?,?)",
            (
                command,
                json.dumps(actions, ensure_ascii=False),
                1 if success else 0,
                app,
                time.time(),
            ),
        )


def find_similar(command, min_similarity=0.85):
    """
    البحث عن أقرب أمر سابق ناجح يشبه الأمر الجديد.
    المطابقة التقريبية fuzzy على النص الموحد.
    يرجع (المهمة أو None, نسبة التشابه)
    """
    init()
    n = normalize(command)
    if not n:
        return None, 0.0
    with _conn() as c:
        rows = c.execute(
            "SELECT id, command, actions FROM tasks WHERE success = 1 ORDER BY id DESC"
        ).fetchall()
    best = None
    best_ratio = 0.0
    for row in rows:
        ratio = difflib.SequenceMatcher(None, n, normalize(row[1])).ratio()
        if ratio > best_ratio:
            best_ratio = ratio
            best = {
                "id": row[0],
                "command": row[1],
                "actions": json.loads(row[2]),
            }
    if best is not None and best_ratio >= min_similarity:
        return best, best_ratio
    return None, best_ratio


def replay(actions, do):
    """
    إعادة تنفيذ تسلسل إجراءات محفوظ.
    do = دالة تنفيذ تُستدعى هكذا: do(action, args)
    """
    results = []
    for step in actions:
        action = step.get("action")
        args = step.get("args", {}) or {}
        if not action:
            continue
        res = do(action, args)
        results.append(res)
        if not res.get("ok"):
            break
    return results


def stats():
    """إحصائيات الذاكرة — تُعرض بـ: python agent.py --stats"""
    init()
    with _conn() as c:
        total = c.execute("SELECT COUNT(*) FROM tasks").fetchone()[0]
        ok = c.execute("SELECT COUNT(*) FROM tasks WHERE success=1").fetchone()[0]
        apps = c.execute(
            "SELECT app, COUNT(*) FROM tasks WHERE success=1 GROUP BY app ORDER BY 2 DESC LIMIT 10"
        ).fetchall()
    return {
        "total": total,
        "successful": ok,
        "top_apps": [{"app": a, "count": n} for a, n in apps],
    }
