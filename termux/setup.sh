#!/data/data/com.termux/files/usr/bin/bash
# سكربت تجهيز Termux لإيكو — شغّله مرة واحدة هكذا:
#   bash setup.sh

set -e

echo "== [1/6] تحديث الحزم =="
pkg update -y

echo "== [2/6] تثبيت بايثون و termux-api و curl =="
pkg install -y python termux-api curl

echo "== [3/6] السماح بالوصول للتخزين (مجلد /sdcard/Eiko) =="
echo "ستُفتح نافذة إذن التخزين — وافق عليها (تحتاجها مرة واحدة فقط)."
termux-setup-storage || true

echo "== [4/6] تجهيز مجلدات بيانات إيكو في /sdcard/Eiko =="
mkdir -p /sdcard/Eiko/logs /sdcard/Eiko/screens /sdcard/Eiko/models 2>/dev/null || {
  echo "(تعذر الآن — سيجرب إيكو إنشاءها عند أول تشغيل بعد منح الإذن)"
}

echo "== [5/6] ملف الأسرار ~/eiko/secrets.json (خارج git) =="
# ملف الأسرار يُنشأ فارغاً إن لم يكن موجوداً — رمز الإقران يُخزن فيه لاحقاً
# بأمر: python eiko.py --pair-token <الرمز المنسوخ من شاشة تطبيق إيكو>
SECRETS="$(cd "$(dirname "$0")/.." && pwd)/secrets.json"
if [ ! -f "$SECRETS" ]; then
  printf '{}' > "$SECRETS"
  chmod 600 "$SECRETS" 2>/dev/null || true
  echo "أُنشئ: $SECRETS (فارغ — سيُملأ بالرمز عند الإقران)"
else
  echo "موجود: $SECRETS"
fi

echo "== [6/6] تحقق سريع =="
python --version

echo ""
echo "=========================================="
echo " تم التجهيز. إيكو جاهز:"
echo " للتشغيل:      python eiko.py \"افتح إنستغرام\""
echo " للصوت:        python eiko.py --listen  (اناديه: يا إيكو + الأمر)"
echo " لتعليم مهمة:  python train.py demo \"اسم المهمة\""
echo ""
echo " مهم بعد تثبيت تطبيق إيكو (مرة واحدة فقط):"
echo "   افتح تطبيق إيكو ← انسخ «رمز الإقران» من الشاشة ← ثم هنا:"
echo "   python eiko.py --pair-token <الرمز>"
echo " بدون الإقران يرفض التطبيق طلبات الوكيل (401)."
echo ""
echo " لا يحتاج إيكو أي مفتاح API للعمل — كل شيء محلي."
echo " (اختياري) طبقات النماذج المحلية llama.cpp: راجع README.md قسم النماذج."
echo " (اختياري) الرؤية السحابية مطفأة افتراضياً — لا تفعّلها إلا وقت الحاجة."
echo "=========================================="
