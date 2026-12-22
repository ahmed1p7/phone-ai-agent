#!/data/data/com.termux/files/usr/bin/bash
# سكربت تجهيز Termux لمشروع «عقل الهاتف» — شغّله مرة واحدة هكذا:
#   bash setup.sh

set -e

echo "== [1/3] تحديث الحزم =="
pkg update -y

echo "== [2/3] تثبيت بايثون و termux-api و curl =="
pkg install -y python termux-api curl

echo "== [3/3] تجهيز مجلد صور الشاشة =="
mkdir -p ~/phonebrain/screens 2>/dev/null || true

echo ""
echo "=========================================="
echo " تم التجهيز. الخطوة الأخيرة (مرة واحدة):"
echo " 1) خذ مفتاح Gemini مجاناً من: https://aistudio.google.com"
echo " 2) اكتب في Termux (بدّل كلمة المفتاح بمفتاحك):"
echo "      echo 'export GEMINI_API_KEY=\"المفتاح_هنا\"' >> ~/.bashrc"
echo " 3) ثم نفّذ:  source ~/.bashrc"
echo ""
echo " للتشغيل:   python agent.py \"افتح إنستغرام\""
echo " للصوت:     python agent.py --listen"
echo "=========================================="
