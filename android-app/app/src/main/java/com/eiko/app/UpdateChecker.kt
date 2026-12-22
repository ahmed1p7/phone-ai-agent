package com.eiko.app

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * فحص القناة عن إصدار أحدث من النسخة المثبتة.
 *
 * القناة عامة → الطلبات بدون توكن.
 * ترجع null إذا كان التطبيق على آخر إصدار (أو ما فيه إصدارات بعد).
 */
object UpdateChecker {

    private const val TAG = "EikoUpdate"

    /** يبدأ الفحص في خيط مستقل (لا يجمّد الواجهة) */
    fun check(callback: (Result<UpdateInfo?>) -> Unit) {
        thread {
            try {
                callback(Result.success(fetchLatest()))
            } catch (e: Exception) {
                Log.w(TAG, "فشل فحص التحديث", e)
                callback(Result.failure(e))
            }
        }
    }

    private fun fetchLatest(): UpdateInfo? {
        // 1) البيان العام — أسرع ولا يخضع لحدود طلب واجهة GitHub
        val manifest = getJson(UpdateConfig.MANIFEST_URL)
        if (manifest != null) {
            val info = fromManifest(manifest)
            return if (info != null && info.versionCode > BuildConfig.VERSION_CODE) {
                Log.i(TAG, "تحديث متاح: " + info.versionName)
                info
            } else {
                Log.i(TAG, "التطبيق محدث بالفعل (البيان)")
                null
            }
        }

        // 2) بديل: واجهة الإصدارات
        val info = fromReleaseApi()
        if (info != null) Log.i(TAG, "تحديث متاح: " + info.versionName)
        return info
    }

    /** البيان العام: {versionCode, versionName, notes, apkUrl, apkSize} */
    private fun fromManifest(m: JSONObject): UpdateInfo? {
        val code = m.optInt("versionCode", 0)
        val url = m.optString("apkUrl", "")
        if (code <= 0 || url.isEmpty()) return null
        return UpdateInfo(
            versionName = m.optString("versionName", "").ifEmpty { code.toString() },
            versionCode = code,
            notes = m.optString("notes", "").trim(),
            apkUrl = url,
            apkSize = m.optLong("apkSize", 0L),
            releaseUrl = m.optString("releaseUrl", "")
        )
    }

    /** واجهة الإصدارات: أحدث release + ملف APK بداخله */
    private fun fromReleaseApi(): UpdateInfo? {
        val release = getJson(UpdateConfig.LATEST_RELEASE_API) ?: return null

        // التاج يحمل رقم الإصدار الداخلي: v3
        val tag = release.optString("tag_name", "").trim()
        var versionCode = tag.removePrefix("v").trim().toIntOrNull() ?: 0
        var versionName = tag.removePrefix("v").trim()

        // البيان داخل الإصدار أدق من التاج
        manifestAsset(release)?.let { m ->
            if (m.optInt("versionCode", 0) > 0) versionCode = m.optInt("versionCode", versionCode)
            if (m.optString("versionName", "").isNotEmpty()) versionName = m.optString("versionName", versionName)
        }

        var apkUrl = ""
        var apkSize = 0L
        val assets = release.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                if (a.optString("name", "").endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url", "")
                    apkSize = a.optLong("size", 0L)
                }
            }
        }
        if (apkUrl.isEmpty()) {
            Log.i(TAG, "الإصدار المنشور بدون ملف APK — لا يوجد تحديث")
            return null
        }

        if (versionCode <= BuildConfig.VERSION_CODE) {
            Log.i(TAG, "التطبيق محدث بالفعل (المحلي=" + BuildConfig.VERSION_CODE + " القناة=" + versionCode + ")")
            return null
        }

        return UpdateInfo(
            versionName = versionName.ifEmpty { versionCode.toString() },
            versionCode = versionCode,
            notes = release.optString("body", "").trim(),
            apkUrl = apkUrl,
            apkSize = apkSize,
            releaseUrl = release.optString("html_url", "")
        )
    }

    /** يبحث عن asset باسم version.json ويحمله */
    private fun manifestAsset(release: JSONObject): JSONObject? {
        val assets = release.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            if (a.optString("name", "") == UpdateConfig.MANIFEST_ASSET) {
                val url = a.optString("browser_download_url", "")
                if (url.isEmpty()) return null
                return getJson(url)
            }
        }
        return null
    }

    /** طلب JSON بسيط مع ترويسة User-Agent (مطلوبة من GitHub) */
    private fun getJson(url: String): JSONObject? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12000
                readTimeout = 12000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", UpdateConfig.USER_AGENT)
            }
            val code = conn.responseCode
            if (code == 404) return null          // ما فيه إصدارات بعد
            if (code !in 200..299) throw IllegalStateException("HTTP $code من $url")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return if (body.isBlank()) null else JSONObject(body)
        } finally {
            conn?.disconnect()
        }
    }
}
