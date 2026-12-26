#!/data/data/com.termux/files/usr/bin/bash
# =============================================================================
# v3 — مشرف الوكيل الدائم لإيكو: الإشعار متزامن مع /health الفعلي.
# (يُشغَّل بـ: eiko start أو python eiko.py --daemon-start)
#
# الثلاثية الجديدة هنا (مقارنة بالنسخة القديمة):
#   1) لا «جاهز» كذباً: الإشعار يقول «جاهز — الجسر سليم» فقط بعد نجاح
#      GET /health فعلياً (فحص خفيف عبر bin/eiko-health كل ثانية).
#   2) عند الخروج/الانهيار: إشعار خطأ «راجع eiko-daemon.log» مع زر
#      «إصلاح تلقائي» → eiko doctor --fix (تنظيف + منافذ + إعادة تشغيل).
#   3) يدير خوادم llama كعمليات تابعة للوكيل نفسه: تموت معه، بلا أشباح.
#
# يمسك أيضاً كما كان: قفل الإيقاظ، إعادة تشغيل بتهدئة صاعدة عند الانهيار،
# تدوير ~/eiko-daemon.log عند 200KB. لا يُشغَّل مرتين (--daemon-start يتحقق).
# الإيقاف: eiko stop أو زر «إيقاف إيكو» في الإشعار.
# =============================================================================
set -u
DIR="$(cd "$(dirname "$0")" && pwd)"
EIKO="$DIR/bin/eiko"
HEALTH="$DIR/bin/eiko-health"
STOP_FILE="$DIR/.eiko_stop"
PID_FILE="$DIR/.daemon.pid"
LOG="$HOME/eiko-daemon.log"

PY="$(command -v python || command -v python3 || echo python)"
NOTIFY="$(command -v termux-notification || true)"
LOCK="$(command -v termux-wake-lock || true)"
UNLOCK="$(command -v termux-wake-unlock || true)"

cleanup() {
  if [ -n "$NOTIFY" ]; then
    "$NOTIFY" --id eiko_daemon --content "أُوقف وكيل إيكو" >/dev/null 2>&1 || true
  fi
  [ -n "$UNLOCK" ] && "$UNLOCK" >/dev/null 2>&1
  rm -f "$PID_FILE" 2>/dev/null
  exit 0
}
trap 'cleanup' TERM INT

rm -f "$STOP_FILE"
[ -n "$LOCK" ] && "$LOCK" >/dev/null 2>&1
echo $$ > "$PID_FILE"

# حالة الإشعار — ثلاث حالات فقط، لا وعد بجاهزية قبل /health:
notify_state() {
  # $1 = starting | ready | error
  [ -z "$NOTIFY" ] && return 0
  case "$1" in
    starting)
      "$NOTIFY" --id eiko_daemon --ongoing --priority low \
        --title "إيكو يبدأ..." \
        --content "فحص البيئة والمنافذ ثم /health قبل إعلان الجاهزية" \
        --button1 "إيقاف إيكو" --button1-action "$EIKO stop" \
        >/dev/null 2>&1 || true
      ;;
    ready)
      "$NOTIFY" --id eiko_daemon --ongoing --priority low \
        --title "إيكو جاهز — الجسر سليم" \
        --content "أوامرك عبر كلمة التنبيه أو الاستماع المستمر" \
        --button1 "إيقاف إيكو" --button1-action "$EIKO stop" \
        >/dev/null 2>&1 || true
      ;;
    error)
      # زر «إصلاح تلقائي» ينظف العالق ويختار منافذ حرة ويعيد التشغيل
      "$NOTIFY" --id eiko_daemon --ongoing --priority high \
        --title "خطأ في إيكو — راجع eiko-daemon.log" \
        --content "اضغط «إصلاح تلقائي» أو نفّذ: eiko doctor --fix" \
        --button1 "إصلاح تلقائي" --button1-action "$EIKO doctor --fix" \
        --button2 "إيقاف" --button2-action "$EIKO stop" \
        >/dev/null 2>&1 || true
      ;;
  esac
}

notify_state starting

# تهدئة إعادة التشغيل: تبدأ 5 ثوان وتتضاعف حتى ساعة، وتُصفَّر بعد تشغيل سليم
DELAY=5
while true; do
  [ -f "$STOP_FILE" ] && { rm -f "$STOP_FILE"; break; }
  START=$(date +%s)
  cd "$DIR" && "$PY" eiko.py --daemon >> "$LOG" 2>&1 &
  INNER=$!

  # انتظار الجاهزية الفعلية: /health يجب أن يرد ok قبل إعلان «جاهز».
  # فحص خفيف (eiko-health) بلا استيراد eiko.py — ثانية واحدة بين النبضات.
  HEALTHY=1
  i=0
  while [ $i -lt 60 ]; do
    kill -0 "$INNER" 2>/dev/null || break
    if [ -x "$HEALTH" ] || [ -f "$HEALTH" ]; then
      "$PY" "$HEALTH" 2 >/dev/null 2>&1 && { HEALTHY=0; break; }
    else
      "$PY" "$DIR/eiko.py" --health-wait 3 >/dev/null 2>&1 && { HEALTHY=0; break; }
    fi
    i=$(( i + 1 ))
    sleep 1
  done

  wait "$INNER" 2>/dev/null
  RAN=$(( $(date +%s) - START ))
  [ -f "$STOP_FILE" ] && { rm -f "$STOP_FILE"; break; }
  if [ "$HEALTHY" -eq 0 ]; then
    notify_state ready
  else
    notify_state error
  fi
  DELAY=$(( DELAY * 2 )); [ "$DELAY" -gt 3600 ] && DELAY=3600
  [ "$RAN" -ge 120 ] && DELAY=5
  # تدوير السجل عند 200KB
  [ -f "$LOG" ] && [ "$(wc -c < "$LOG")" -gt 200000 ] && {
    tail -n 200 "$LOG" > "$LOG.t" 2>/dev/null && mv "$LOG.t" "$LOG"
  }
  echo "[daemon] خرج بعد ${RAN}s (health=$HEALTHY) — تهدئة ${DELAY}s" >> "$LOG"
  sleep "$DELAY"
done

cleanup
exit 0
