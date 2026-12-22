#!/data/data/com.termux/files/usr/bin/bash
# سكربت تجهيز Termux لإيكو — شغّله مرة واحدة هكذا:
#   bash setup.sh

set -e

echo "== [1/5] تحديث الحزم =="
pkg update -y

echo "== [2/5] تثبيت بايثون و termux-api و curl =="
pkg install -y python termux-api curl

echo "== [3/5] السماح بالوصول للتخزين (مجلد /sdcard/Eiko) =="
echo "ستُفتح نافذة إذن التخزين — وافق عليها (تحتاجها مرة واحدة فقط)."
termux-setup-storage || true

echo "== [4/5] تجهيز مجلدات بيانات إيكو في /sdcard/Eiko =="
mkdir -p /sdcard/Eiko/logs /sdcard/Eiko/screens /sdcard/Eiko/models 2>/dev/null || {
  echo "(تعذر الآن — سيجرب إيكو إنشاءها عند أول تشغيل بعد منح الإذن)"
}

echo "== [5/5] تحقق سريع =="
python --version

echo ""
echo "=========================================="
echo " تم التجهيز. إيكو جاهز:"
echo " للتشغيل:      python eiko.py \"افتح إنستغرام\""
echo " للصوت:        python eiko.py --listen  (اناديه: يا إيكو + الأمر)"
echo " لتعليم مهمة:  python train.py demo \"اسم المهمة\""
echo ""
echo " لا يحتاج إيكو أي مفتاح API للعمل — كل شيء محلي."
echo " (اختياري) طبقات النماذج المحلية llama.cpp: راجع README.md قسم النماذج."
echo " (اختياري) الرؤية السحابية مطفأة افتراضياً — لا تفعّلها إلا وقت الحاجة."
echo "=========================================="
