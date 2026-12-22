package com.phonebrain.app

import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.util.HashMap

/**
 * خادم HTTP المحلي (NanoHTTPD) — مستقبل أوامر وكيل بايثون.
 * مسارات:
 *   GET  /ping     → حالة الخدمة
 *   GET  /screen   → شجرة عناصر الشاشة الحالية JSON
 *   GET  /apps     → قائمة التطبيقات
 *   GET  /logs     → آخر سجلات العمليات
 *   POST /action   → تنفيذ إجراء، الجسم: {"action":"tap","args":{"x":1,"y":2}}
 * مقيد بـ 127.0.0.1 فقط — لا يستقبل اتصالات خارجية.
 */
class ControlServer(private val service: DeviceControlService) :
    NanoHTTPD("127.0.0.1", DeviceControlService.PORT) {

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        return try {
            val uri = session.uri.trim().trimEnd('/').ifEmpty { "/" }
            when (session.method) {
                NanoHTTPD.Method.GET -> when (uri) {
                    "/", "/ping" -> json(ping())
                    "/screen" -> json(service.buildScreenJson())
                    "/apps" -> json(service.appsJson())
                    "/logs" -> json(logs())
                    else -> status(404, "مسار غير معروف: $uri")
                }
                NanoHTTPD.Method.POST -> when (uri) {
                    "/action" -> handleAction(session)
                    else -> status(404, "مسار غير معروف: $uri")
                }
                else -> status(405, "طريقة غير مدعومة")
            }
        } catch (e: Exception) {
            status(500, "خطأ داخلي في الخادم: ${e.message}")
        }
    }

    private fun handleAction(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val files = HashMap<String, String>()
        try {
            session.parseBody(files)
        } catch (e: Exception) {
            return status(400, "تعذر قراءة جسم الطلب: ${e.message}")
        }
        val raw = files["postData"] ?: ""
        if (raw.isBlank()) {
            return status(400, "جسم الطلب فارغ — أرسل JSON مثل: {\"action\":\"home\",\"args\":{}}")
        }
        return try {
            val body = JSONObject(raw)
            val action = body.optString("action")
            val args = body.optJSONObject("args") ?: JSONObject()
            if (action.isBlank()) {
                status(400, "الحقل action مطلوب")
            } else {
                val result = service.doAction(action, args)
                if (result.optBoolean("ok", false)) {
                    DeviceControlService.log("نجح: $action — ${result.optString("detail", "")}")
                } else {
                    DeviceControlService.log("فشل: $action — ${result.optString("error", "")}")
                }
                json(result)
            }
        } catch (e: org.json.JSONException) {
            status(400, "JSON غير صالح: ${e.message}")
        }
    }

    private fun ping(): JSONObject {
        return JSONObject()
            .put("ok", true)
            .put("service", DeviceControlService.connected)
            .put("current_app", DeviceControlService.currentPackage)
    }

    private fun logs(): JSONObject {
        return JSONObject()
            .put("ok", true)
            .put("logs", JSONArray(DeviceControlService.getLogs()))
    }

    private fun json(o: JSONObject): NanoHTTPD.Response {
        return newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "application/json; charset=utf-8",
            o.toString()
        )
    }

    private fun status(code: Int, msg: String): NanoHTTPD.Response {
        val st = NanoHTTPD.Response.Status.lookup(code)
            ?: NanoHTTPD.Response.Status.INTERNAL_ERROR
        return newFixedLengthResponse(
            st,
            "application/json; charset=utf-8",
            JSONObject().put("ok", false).put("error", msg).toString()
        )
    }
}
