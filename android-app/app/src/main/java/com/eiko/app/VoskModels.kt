package com.eiko.app

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * (v4 — الصوت المحلي الكامل) — إدارة نموذجي Vosk داخل التطبيق:
 * التحميل بنقرة واحدة من شاشة الإعدادات (بلا نسخ ملفات يدوي)، التحقق،
 * والمسارات القانونية — بنفس أسلوب PhoneDive: نموذج صغير خفيف لكلمة
 * التنبيه دائماً في الخلفية + نموذج عربي أثقل يفك الأوامر كلها محلياً.
 *
 * الصوت لا يخرج من الهاتف إطلاقاً — لا سيرفر ولا مفتاح ولا حساب:
 *   - wake-model/     نموذج Vosk الصغير (en-us 0.15، ~40MB) لكلمة «يا إيكو»
 *   - wake-model-ar/  نموذج Vosk العربي (ar-mgb2 0.4، ~318MB) لأوامرك
 *
 * مجلدا النماذج يوضعان في مجلد ملفات التطبيق (Android/data/com.eiko.app/files/)
 * أو مجلد ملفاته الداخلية — نفس مكان wake-model الحالي في modelDir().
 */
object VoskModels {

    enum class Kind(val dirName: String) {
        WAKE("wake-model"),
        ARABIC("wake-model-ar")
    }

    const val WAKE_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
    const val ARABIC_URL = "https://alphacephei.com/vosk/models/vosk-model-ar-mgb2-0.4.zip"
    const val WAKE_SIZE_MB = 40
    const val ARABIC_SIZE_MB = 318

    fun url(kind: Kind): String = if (kind == Kind.WAKE) WAKE_URL else ARABIC_URL
    fun sizeMb(kind: Kind): Int = if (kind == Kind.WAKE) WAKE_SIZE_MB else ARABIC_SIZE_MB

    /** المجلد القانوني للنموذج (إن وُجد فعلاً بصيغة Vosk صالحة: ملف conf) */
    fun dir(context: Context, kind: Kind): File? {
        for (base in listOf(context.getExternalFilesDir(null), context.filesDir)) {
            if (base == null) continue
            val d = File(base, kind.dirName)
            if (d.isDirectory && File(d, "conf").exists()) return d
        }
        return null
    }

    /** هل النموذج موجود وجاهز؟ */
    fun present(context: Context, kind: Kind): Boolean = dir(context, kind) != null

    /**
     * تنزيل النموذج وفكه إلى مجلده القانوني. يعيد رسالة نجاح/خطأ بالعربية.
     * onProgress يُستدعى من خيط التنزيل نفسه (الواجهة توظفها عبر runOnUiThread):
     *   (percent 0..100, humanNote)
     * التنزيل → ملف zip مؤقت → فك محتويات الجذر (شيل أول مسمى في المسار)
     * إلى مجلد مؤقت → تحقق (conf موجود) → نقل ذري إلى المجلد النهائي.
     * أي فشل = تنظيف كامل والمحاولة تُعاد — لا مجلدات نصف مكسورة.
     */
    fun download(context: Context, kind: Kind,
                 onProgress: (Int, String) -> Unit): Result<File> {
        val finalBase = context.getExternalFilesDir(null) ?: context.filesDir
        val finalDir = File(finalBase, kind.dirName)
        val cache = File(context.cacheDir, "vosk-dl-${kind.dirName}")
        val zipFile = File(cache, "model.zip")
        val extractDir = File(cache, "extract")
        try {
            cache.deleteRecursively()
            cache.mkdirs()
            onProgress(0, "تنزيل النموذج… (قد يستغرق دقائق على واي فاي)")

            // ١) التنزيل مع تقدم مبني على الطول من الترويسة
            val total = downloadZip(url(kind), zipFile, onProgress)
            onProgress(100, "فك الضغط…")

            // ٢) فك الضغط — أول مسمى في المسار (اسم مجلد النموذج داخل الـzip) يُشال
            extractDir.mkdirs()
            unzipStripRoot(zipFile, extractDir)

            // ٣) التحقق: مجلد Vosk صالح (ملف conf في الجذر)
            val extracted = pickModelRoot(extractDir)
                ?: return Result.failure(IOException(
                    "الملف المفكوك ليس نموذج Vosk صالحاً (بلا conf) — أعد التنزيل"))

            // ٤) نقل ذري إلى المكان القانوني (بلا مزامنة متعددة الخيوط:
            //    زر التنزيل يُعطَّل أثناء التنزيل في الواجهة)
            finalDir.deleteRecursively()
            if (!extracted.renameTo(finalDir)) {
                // rename بين مجلدين مختلفين قد يفشل على بعض الأجهزة — نسخ احتياطي
                copyTree(extracted, finalDir) ?: return Result.failure(IOException(
                    "تعذر تثبيت النموذج في ${finalDir.absolutePath}"))
            }
            return Result.success(finalDir)
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            try { zipFile.delete() } catch (_: Exception) {}
            try { extractDir.deleteRecursively() } catch (_: Exception) {}
        }
    }

    // ================= البلاط الداخلي =================

    private fun downloadZip(urlText: String, dest: File,
                            onProgress: (Int, String) -> Unit): Long {
        HttpURLConnection.setFollowRedirects(true)
        val conn = URL(urlText).openConnection() as HttpURLConnection
        conn.connectTimeout = 30000
        conn.readTimeout = 120000
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK)
                throw IOException("HTTP $code من خادم النماذج — جرّب لاحقاً")
            val total = conn.contentLengthLong   // قد يكون -1 (تشغيل كامل بلا طول)
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(64 * 1024)
                var done = 0L
                var lastPct = -1
                while (true) {
                    val n = conn.inputStream.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val pct = ((done * 100) / total).toInt()
                        if (pct != lastPct && pct % 5 == 0) {
                            lastPct = pct
                            onProgress(pct, "التنزيل… $pct٪ من ${total / 1048576}MB")
                        }
                    } else if (done % (8L * 1048576) < 65536) {
                        onProgress(-1, "التنزيل… ${done / 1048576}MB (طول غير معلن)")
                    }
                }
                out.flush()
            }
            if (dest.length() < 1024 * 1024)
                throw IOException("ملف التنزيل أصغر من 1MB — اتصل مكسور")
            return dest.length()
        } finally {
            conn.disconnect()
        }
    }

    /** فك zip مع إزالة أول مسمى في المسار (vosk-model-xxx/conf → conf) + حماية zip-slip */
    private fun unzipStripRoot(zipFile: File, targetDir: File) {
        ZipInputStream(FileInputStream(zipFile)).use { zin ->
            var entry = zin.nextEntry
            while (entry != null) {
                val name = entry.name.replace('\\', '/')
                if (!name.isEmpty() && !name.endsWith("/")) {
                    var rel = name
                    val firstSlash = rel.indexOf('/')
                    if (firstSlash > 0) rel = rel.substring(firstSlash + 1)
                    if (rel.isNotEmpty() && !rel.startsWith("..")) {
                        val dest = File(targetDir, rel)
                        val canonical = dest.canonicalPath
                        if (canonical.startsWith(targetDir.canonicalPath + File.separator)) {
                            dest.parentFile?.mkdirs()
                            FileOutputStream(dest).use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = zin.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                    }
                }
                zin.closeEntry()
                entry = zin.nextEntry
            }
        }
    }

    /** مجلد جذر النموذج المفكوك: نفكّه مباشرة، أو نجد أول ابن فيه conf */
    private fun pickModelRoot(extractDir: File): File? {
        if (File(extractDir, "conf").exists()) return extractDir
        val kids = extractDir.listFiles() ?: return null
        for (k in kids) {
            if (k.isDirectory && File(k, "conf").exists()) return k
        }
        return null
    }

    /** نسخ شجرة ملفات احتياطاً إن فشل rename — يعيد null عند الفشل */
    private fun copyTree(src: File, dest: File): File? {
        return try {
            dest.mkdirs()
            val srcRoot = src.absolutePath
            src.walkTopDown().forEach { f ->
                val rel = f.absolutePath.removePrefix(srcRoot).trimStart('/')
                val target = if (rel.isEmpty()) dest else File(dest, rel)
                if (f.isDirectory) target.mkdirs()
                else {
                    target.parentFile?.mkdirs()
                    f.copyTo(target, overwrite = true)
                }
            }
            if (File(dest, "conf").exists()) dest else null
        } catch (_: Exception) {
            null
        }
    }
}
