# Eiko-Dive — الوكيل الغاطس المحلي (رسم مجسّم لـ PhoneDive بلا سحابة)

> **المرجع التصميمي**: `tamtom/phonedive` — نُسخت المعمارية والسلوك
> (خدمة إمكانية وصول، حلقة see→think→act، Set-of-Marks، settle detection،
> استماع مستمر + كلمة تنبيه، زر عائم + Tile) **دون أي مزود ذكاء سحابي**:
> لا Gemini ولا OpenAI ولا Claude ولا DeepSeek ولا OpenRouter ولا أي API خارجي.

## 1) المعمارية (ثلاث طبقات — كلها داخل الهاتف)

```
┌────────────────────────────────────────────────────────────┐
│  تطبيق إيكو (Kotlin) — «اليد والعين»                        │
│  • DeviceControlService (AccessibilityService): شجرة العناصر│
│    + ScreenTreeExtractor → som (#N) + signature (SHA-256)   │
│    + تنفيذ tap/type/scroll/back/home/open_app…             │
│  • WakeWordService v4: استماع مستمر محلي (Vosk) + AEC       │
│  • OverlayOrb + DiveTile: تفعيل بنقرة/سحبة إعدادات          │
│  • ControlServer (127.0.0.1:8080 + X-Eiko-Token)            │
└──────────────────────┬─────────────────────────────────────┘
                       │ HTTP loopback (رمز الإقران)
┌──────────────────────▼─────────────────────────────────────┐
│  عقل Termux (Python) — «الدماغ»                             │
│  • dive_agent.py: حلقة see→think→act (سقف 30 خطوة)          │
│  • screen_reader.py / action_executor.py / local_model.py   │
│  • settle_detector.py: استقرار بالبصمة لا بالزمن             │
│  • voice_loop.py: الحلقة الصوتية الاحتياطية + بارج-إن       │
└──────────────────────┬─────────────────────────────────────┘
                       │ 127.0.0.1 (منفذ llama)
┌──────────────────────▼─────────────────────────────────────┐
│  llama-server (llama.cpp) — النموذج: Qwen2.5-1.5B Q4_K_M    │
│  أعلام من config.inference: -ngl -1 --no-mmap -np 1 -t 4   │
└────────────────────────────────────────────────────────────┘
```

## 2) الحلقة (قلب النظام)

```python
# dive_agent.run_task(task, max_steps=30)
for step in range(1, max_steps + 1):
    screen = screen_reader.capture()        # 1. SEE: عناصر مرقمة + بصمة
    decision = local_model.decide(...)       # 2. THINK: JSON من llama.cpp المحلي
    result = action_executor.execute(...)    # 3. ACT: عبر التطبيق (بوابة الأمان نفسها)
    settle_detector.wait_for_settle(...)     # 4. SETTLE: بصمة ثابتة 300ms = مستقرة
    # 5. كاسر الحلقة: (بصمة، فعل) مكرر → إعادة تفكير → إيقاف إن تكرر
    # 6. stuck: الشاشة لم تتغير بعد الإجراء → تنبيه النموذج بأسلوب آخر
```

## 3) Set-of-Marks (لغة النموذج)

```
#1 button "الوضع الداكن" (540, 980)
#2 field "بحث" (540, 260)
#3 toggle "بلوتوث" (180, 720) [disabled]
```
- يبنيها التطبيق (`ScreenTreeExtractor.kt`) في نفس مرور الشجرة —
  والوكيل يقرأها من `/screen`. مع **احتياط توافق**: تطبيق قديم بلا `som`
  → يبنيها `screen_reader.py` من `ui_tree` (لا ينكسر شيء عند التحديث الجزئي).
- قرار النموذج يستهدف `{"mark": 3}` (أو label/إحداثيات) → يُحل إلى
  `click_node` على معرف العنصر الحقيقي.

## 4) settle detection (بدل sleep ثابت)

`settle_detector.wait_for_settle()`: يستقصي بصمة الشاشة كل 250ms —
ثبات 300ms = مستقرة؛ تغيّر مستمر > 3s = مهلة (يقرر الوكيل بعدها).
`changed=False` بعد فعل = الفعل غالباً لم يعمل شيئاً (نقر فشل) —
يرصده dive_agent بعداد stuck.

## 5) الصوت (محلي بالكامل) — وجذر «مشكلة السماع»

| المكوّن | الحل المحلي |
|---|---|
| كلمة التنبيه | WakeWordService v4 في التطبيق — Vosk + مطابقة عربية مرنة |
| التعرف (STT) | Vosk محلي (نموذج عربي) أو whisper.cpp — بلا إنترنت |
| TTS | `termux-tts-speak` / نطق التطبيق |
| بارج-إن | التطبيق: AEC + تهدئة صدى ثانيتين بعد كل تسليم؛ Termux: «اسكت» يقتل النطق |
| تنسيق الميكروفون | `voice_loop` يعمل pause/resume لاستماع التطبيق — لا تنافس أبداً |

المسار المعتاد: التطبيق يستمع دائماً → يسلّم نص الأمر إلى وكيل Termux الدائم
(`POST /wake-command` برمز الإقران) → `_on_command` يوجهه إلى القلب الغاطس
عند `dive.enabled=true` → النتيجة تُنطق وتُشعر.
المسار الاحتياطي/PTT: `eiko --dive` (بلا نص) → `voice_loop.py`.

## 6) اختيار النموذج على A54 (8GB RAM)

- **الافتراضي**: نفس خادم نص إيكو (Qwen2.5-1.5B Q4_K_M ~1GB) — دماغ واحد
  مشترك في الرام بين إيكو والدive (بدل نسختين متوازيتين).
- **الترقية**: ضع مسار GGUF أقوى في `config.json → local_text_model`
  (أي نموذج متوافق مع llama.cpp يعمل — بلا تغيير أي كود).
- `dive.back_model` / `dive.front_model`: خانات اختيارية لتشغيل نموذج
  ثانٍ خاص بالوكيل — **فارغة افتراضياً** حفاظاً على رام A54.
- `config.json → inference`: `-ngl -1 --no-mmap -np 1 -t 4` تمرر لخادم llama
  (على بناء Termux CPU-only تُتجاهل `-ngl` بأمان).

## 7) التكامل مع إيكو القائم (ما لم يُعَد كتابته)

| المطلوب في المواصفة | الموجود أصلاً في إيكو |
|---|---|
| EikoDiveService.kt | `DeviceControlService.kt` (نفس الخدمة — بلا تكرار) |
| VoiceEngine.kt | `WakeWordService.kt` + `VoskModels.kt` + `MicOwner.kt` |
| ControlServer.kt + TokenGate.kt | موجودة أصلاً (8080 + X-Eiko-Token) |
| executor.py | `action_executor.py` يستدعي نفس `phone.do` و`security.check_action` |
| verify_loop.py | `settle_detector` + عدّاد stuck + كاسر الحلقة |
| learning.py (episodic) | `learning.observe_task()` يُستدعى بعد كل مهمة |

## 8) التحقق من عدم الاتصال الخارجي

```bash
# في المستودع — لا نتائج مطلوبة:
grep -rn "gemini\\|openai\\|anthropic\\|deepseek\\|openrouter" termux/ android-app/ --include=*.py --include=*.kt
# كل خوادم الوكيل على loopback حصراً:
grep -rn "127.0.0.1" termux/phone.py termux/local_models.py
# على الهاتف أثناء التشغيل (Android 14 يحجب /proc/net — عبر التطبيق):
curl http://127.0.0.1:8080/ping -H "X-Eiko-Token: <رمزك>"
```

## 8.1) الطبقة السحابية القديمة — معطّلة هيكلياً (مسجّلة)

كان في المستودع وحدة `termux/brain.py` (طبقة رؤية سحابية اختيارية بـ Gemini)
معطلة افتراضياً في config (`cloud_vision=false`). تطبيقاً للقيد الإلزامي
«محلي بالكامل بلا استثناء» أُضيف قفل هيكلي مزدوج: الوحدة ترفض العمل
(قرار done فوري بلا أي اتصال) ما لم يضبط المستخدم صراحةً
`EIKO_ALLOW_CLOUD=1`. لا يمر أي بايت من هاتفك إلى أي خادم في المسار الافتراضي.

## 9) الاختبارات

```bash
cd termux && python test_dive.py   # 45 فحصاً بلا هاتف ولا نموذج ولا إنترنت
```
تشمل: بناء SoM (الجديد والاحتياط)، البصمة (ثبات/تغيّر)، حل الأهداف
(mark/label/xy/node)، المرادفات، تحليل قرار JSON، الحلقة (نجاح/كاسر/سقف)،
settle (ثبات/تغيّر/مهلة)، voice_loop (تنسيق الميكروفون، بارج-إن)، توجيه
`_on_command`، أعلام llama.

## 10) قيود معروفة (موثقة بلا ادعاء)

- النموذج الافتراضي 1.5B: يتطلب برومبت صارم؛ في بعض الشاشات المعقدة قد
  يحتاج خطوات أكثر — كاسر الحلقة وسقف 30 يمنع التيه، و`logs/dive.log`
  يوثق كل مهمة للمراجعة.
- القيادة البصرية (لقطة + SoM على الصورة) متاحة عبر `/screen?screenshot=1`
  القائم، لكن الحلقة الافتراضية نصية الشجرة فقط (أسرع وأخف للرام).
- `front_model` (نموذج محادثة خفيف عبر LiteRT-LM/AICore) خانة موجودة لكن
  بلا تكامل runtime — الوكيل يعمل بخادم llama واحد (موثق في القسم 6).
