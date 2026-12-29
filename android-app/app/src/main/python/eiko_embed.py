# -*- coding: utf-8 -*-
"""
Eiko-Dive 3.1 — نقطة تشغيل الوكيل داخل الـ APK (Chaquopy).

يضبط مجلد البيانات ورمز الإقران من ملفات التطبيق، ثم يشغّل خادم الوكيل
المحلي على 127.0.0.1:8090 (نفس نقطة النهاية في وضع Termux: POST
/wake-command + GET /health) في خيط خلفي — فيعمل التطبيق والواجهة دون أي
تغيير. لا شبكة خارجية ولا أي مفتاح حساب.
"""
import os
import threading


def _read_token(app_files_dir):
    """رمز الإقران يكتبه التطبيق في files/eiko-token"""
    try:
        with open(os.path.join(app_files_dir, "eiko-token"), "r", encoding="utf-8") as f:
            return f.read().strip()
    except Exception:
        return ""


def _configure_paths(app_files_dir):
    data_dir = os.path.join(app_files_dir, "eiko")
    for sub in ("", "logs", "models"):
        os.makedirs(os.path.join(data_dir, sub), exist_ok=True)
    os.environ["EIKO_DATA_DIR"] = data_dir
    os.environ.setdefault("EIKO_TOKEN", _read_token(app_files_dir))
    return data_dir


def start(app_context):
    """يبدأ خادم الوكيل في خيط خلفي ويعود فوراً (لا يحجب خدمة أندرويد)."""
    files_dir = str(app_context.getFilesDir().getAbsolutePath())
    data_dir = _configure_paths(files_dir)

    def _run():
        try:
            # استيراد متأخر: إعدادات المسار تسبق استيراد وحدات الوكيل
            import eiko
            eiko.daemon_mode()
        except Exception:
            try:
                import traceback
                with open(os.path.join(data_dir, "logs", "embed-error.log"), "a",
                          encoding="utf-8") as f:
                    f.write(traceback.format_exc() + "\n")
            except Exception:
                pass

    threading.Thread(target=_run, name="eiko-brain", daemon=True).start()
    return {"ok": True, "port": 8090, "data_dir": data_dir}


def status():
    """حالة الوكيل المضمّن — يستدعيها Kotlin لعرضها في الواجهة"""
    return {
        "ok": True,
        "python": os.sys.version.split()[0],
        "data_dir": os.environ.get("EIKO_DATA_DIR", ""),
        "has_token": bool(os.environ.get("EIKO_TOKEN")),
    }
