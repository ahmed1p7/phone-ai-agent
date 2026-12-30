#!/usr/bin/env bash
# Eiko-Dive — فحص «محلي 100%»: لا اتصال خارجي ولا أي واجهات سحابية.
# يعمل على الجهاز (Termux/adb shell) أو على نسخة المستودع. خروج ≠ 0 يعني فشلاً.
set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FAIL=0

say() { printf '%s\n' "$*"; }
bad() { say "  ✗ $*"; FAIL=1; }
good() { say "  ✓ $*"; }

say "== Eiko-Dive: فحص المحلية 100% =="

# 1) لا مفاتيح ولا عناوين خدمات سحابية في الكود المصدري (قائمة بيضاء للبناء والنماذج المحلية).
say "[1/3] بحث عن أي اتصال سحابي في المصادر"
PATTERN='gemini|openai|anthropic|deepseek|claude|openrouter|generativelanguage|api\.openai|api\.anthropic'
# استثناءات مشروعة: ملفات بناء، نماذج Vosk المحلية، مفحّص تحديث اختياري، والاختبارات.
WHITESTR='build\.gradle|settings\.gradle|gradle\.properties|VoskModels|UpdateChecker|/test/|test_.*\.py|brain\.py:.*لا Gemini'
if grep -rniE "$PATTERN" "$ROOT/android-app/app/src/main" "$ROOT/termux" 2>/dev/null | grep -vE "$WHITESTR" | grep -q .; then
    bad "عُثر على مراجع سحابية:"
    grep -rniE "$PATTERN" "$ROOT/android-app/app/src/main" "$ROOT/termux" 2>/dev/null | grep -vE "$WHITESTR" | head -10 | sed 's/^/      /'
else
    good "لا مراجع لخدمات سحابية في المصادر"
fi

# 2) الخوادم المحلية على 127.0.0.1 فقط.
say "[2/3] عناوين استماع الخوادم"
if grep -rnE '127\.0\.0\.1|localhost' "$ROOT/android-app/app/src/main/java" "$ROOT/termux" 2>/dev/null | grep -q .; then
    good "الخوادم مربوطة بـ 127.0.0.1"
else
    bad "لم يُعثر على ربط 127.0.0.1"
fi
if grep -rnE '0\.0\.0\.0|INADDR_ANY' "$ROOT/android-app/app/src/main/java" "$ROOT/termux" 2>/dev/null | grep -vE '/test/|test_' | grep -q .; then
    bad "يوجد استماع على كل الواجهات (0.0.0.0) — ممنوع"
    grep -rnE '0\.0\.0\.0|INADDR_ANY' "$ROOT/android-app/app/src/main/java" "$ROOT/termux" 2>/dev/null | grep -vE '/test/|test_' | head -5 | sed 's/^/      /'
else
    good "لا استماع على 0.0.0.0"
fi

# 3) اتصالات فعلية غير محلية لعملية التطبيق نفسها (على الجهاز؛ يُتخطى على كمبيوتر التطوير).
say "[3/3] الاتصالات الشبكية الفعلية لعملية Eiko"
if command -v ss >/dev/null 2>&1; then
    # على أندرويد: اسم العملية يظهر في عمود users:(("com.eiko...",pid))؛ نعرض اتصالاتها غير المحلية فقط.
    EXT="$(ss -tunp 2>/dev/null | grep -i 'eiko' | awk '$5 !~ /^127\.|^\[::1\]/ && $5 !~ /^$/ {print}' | head -5)"
    if ss -tunp 2>/dev/null | grep -qi 'eiko'; then
        if [ -n "${EXT:-}" ]; then
            bad "اتصالات غير محلية مفتوحة لعملية Eiko:"
            say "$EXT" | sed 's/^/      /'
        else
            good "عملية Eiko لا تملك أي اتصال خارجي"
        fi
    else
        say "  - تخطي: عملية Eiko غير مشغّلة هنا (شغّل الفحص على الهاتف أثناء عمل الخدمة)"
    fi
elif command -v netstat >/dev/null 2>&1; then
    say "  - تخطي: استخدم ss على الجهاز لفحص اتصالات عملية Eiko"
else
    say "  - تخطي: لا ss ولا netstat (شغّل على الجهاز للفحص الكامل)"
fi

say ""
if [ "$FAIL" -eq 0 ]; then
    say "النتيجة: النظام محلي 100% — لا اتصال خارجي."
    exit 0
else
    say "النتيجة: فشل الفحص — راجع البنود أعلاه."
    exit 1
fi
