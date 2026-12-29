package com.eiko.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Eiko-Dive 3.5 — تشغيل النموذج المحلي: llama-server مضمّن كـ
 * jniLibs/arm64-v8a/libllama-server.so (ملف تنفيذي) يُشغَّل كعملية فرعية
 * مقيدة بـ 127.0.0.1:8081 فقط، بأعلام Exynos 1380: -ngl -1 (GPU أسرع من NPU
 * بـ 1.4x) و--no-mmap و-np 1 و-t 4. النموذج ملف .gguf يستورده المستخدم من
 * تخزينه (SAF) — لا تنزيل من أي شبكة.
 */
object LlamaServerLauncher {
    const val HOST = "127.0.0.1"
    const val PORT = 8081
    private var process: Process? = null

    @Volatile private var logTail = ""
    @Volatile var status = "idle"
        private set

    fun modelFile(context: Context): File? {
        val dir = File(context.filesDir, "models")
        if (!dir.isDirectory) return null
        return dir.listFiles()
            ?.filter { it.isFile && it.extension.equals("gguf", true) }
            ?.maxByOrNull { it.length() }
    }

    fun binaryPath(context: Context): String? {
        val native = File(context.applicationInfo.nativeLibraryDir, "libllama-server.so")
        if (native.isFile) return native.absolutePath
        val manual = File(context.filesDir, "bin/llama-server")
        if (manual.isFile) return manual.absolutePath
        return null
    }

    fun readiness(context: Context): JSONObject {
        val model = modelFile(context)
        return JSONObject()
            .put("ok", model != null && binaryPath(context) != null)
            .put("model", model?.name ?: JSONObject.NULL)
            .put("model_mb", model?.let { it.length() / (1024 * 1024) } ?: 0)
            .put("running", process?.isAlive == true)
            .put("status", status)
    }

    fun start(context: Context): Boolean {
        if (process?.isAlive == true) return true
        val model = modelFile(context) ?: run { status = "no_model"; return false }
        val binary = binaryPath(context) ?: run { status = "no_binary"; return false }
        val cfg = inferenceConfig(context)
        val cmd = ArrayList<String>().apply {
            add(binary); add("-m"); add(model.absolutePath)
            add("--host"); add(HOST); add("--port"); add(PORT.toString())
            add("-ngl"); add(cfg.optInt("n_gpu_layers", -1).toString())
            add("-t"); add(cfg.optInt("n_threads", 4).toString())
            add("-np"); add(cfg.optInt("n_parallel", 1).toString())
            if (cfg.optBoolean("use_mmap", true)) add("--no-mmap")
            add("-c"); add(cfg.optInt("context", 2048).toString())
        }
        status = "starting"
        return try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
            val proc: Process = pb.start()
            process = proc
            DeviceControlService.log("النموذج المحلي: بدء llama-server (${model.name}) على $HOST:$PORT")
            Thread({
                try {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) logTail = (logTail + "\n" + line).takeLast(4000)
                    }
                } catch (_: Exception) {}
            }, "llama-log").start()
            val ok = awaitHealth(120_000L)
            status = if (ok) "running" else "failed"
            if (!ok) { DeviceControlService.log("النموذج المحلي: لم يستجب — ${lastErrorLine()}"); stop() }
            ok
        } catch (e: Exception) {
            status = "error"; DeviceControlService.log("النموذج المحلي: فشل — ${e.message}"); false
        }
    }

    fun stop() {
        try {
            process?.destroy()
            process?.waitFor(2, TimeUnit.SECONDS)
            if (process?.isAlive == true) process?.destroyForcibly()
        } catch (_: Exception) {}
        process = null; status = "stopped"
    }

    private fun awaitHealth(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (process?.isAlive != true) return false
            if (ping()) return true
            try { Thread.sleep(250) } catch (_: Exception) { return false }
        }
        return false
    }

    fun ping(): Boolean = try {
        val c = URL("http://$HOST:$PORT/health").openConnection() as HttpURLConnection
        c.connectTimeout = 800; c.readTimeout = 800
        val code = c.responseCode
        c.disconnect(); code == 200
    } catch (_: Exception) { false }

    fun lastErrorLine(): String = logTail.trim().lines().lastOrNull { it.isNotBlank() }?.take(200) ?: ""

    fun inferenceConfig(context: Context): JSONObject = try {
        JSONObject(context.assets.open("eiko-config.json").bufferedReader().readText())
            .optJSONObject("inference") ?: JSONObject()
    } catch (_: Exception) { JSONObject() }
}
