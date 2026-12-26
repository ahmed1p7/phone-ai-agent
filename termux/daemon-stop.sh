#!/data/data/com.termux/files/usr/bin/sh
# v3 — زر «إيقاف إيكو» في الإشعار يستدعي هذا السكربت.
# الإيقاف الآن موحّد: bin/eiko stop يوقف المشرف + الوكيل + خوادم llama
# مع تحقق نهائي وينظف ملفات الحالة والأقفال — لا «ما زال حياً» بعدها.
# (ملف .eiko_stop احتياط قديم للتوافق مع أي نسخة سابقة على الهاتف.)
export PATH="/data/data/com.termux/files/usr/bin:$PATH"
DIR="${0%/*}"
"$DIR/bin/eiko" stop 2>/dev/null || touch "$DIR/.eiko_stop" 2>/dev/null
termux-notification --id eiko_daemon --content "أُوقف وكيل إيكو" >/dev/null 2>&1
exit 0
