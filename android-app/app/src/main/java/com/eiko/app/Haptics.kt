package com.eiko.app

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Eiko-Dive 1.5 — الاهتزازات الدلالية: نقر خفيف، بدء مهمة، رفض قوي، نجاح،
 * نبض Push-to-Talk، وتأكيد مخاطر. كلها محلية عبر خدمة اهتزاز النظام.
 */
object Haptics {
    private fun vibrator(context: Context): Vibrator? = try {
        if (Build.VERSION.SDK_INT >= 31) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    } catch (_: Exception) { null }

    private fun has(v: Vibrator?) = try { v?.hasVibrator() == true } catch (_: Exception) { false }

    fun tap(context: Context) = one(context, VibrationEffect.EFFECT_CLICK, 12)
    fun taskStart(context: Context) = one(context, VibrationEffect.EFFECT_HEAVY_CLICK, 40)
    fun success(context: Context) = one(context, VibrationEffect.EFFECT_TICK, 20)
    fun risk(context: Context) = one(context, VibrationEffect.EFFECT_HEAVY_CLICK, 60)
    fun pttPulse(context: Context) = one(context, VibrationEffect.EFFECT_CLICK, 10)

    fun reject(context: Context) {
        val v = vibrator(context)
        if (!has(v)) return
        try {
            v?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 60, 90, 60), intArrayOf(0, 200, 0, 160), -1))
        } catch (_: Exception) {}
    }

    private fun one(context: Context, effectId: Int, fallbackMs: Long) {
        val v = vibrator(context)
        if (!has(v)) return
        try { v?.vibrate(VibrationEffect.createPredefined(effectId)) } catch (_: Exception) {
            try { v?.vibrate(VibrationEffect.createOneShot(fallbackMs, VibrationEffect.DEFAULT_AMPLITUDE)) } catch (_: Exception) {}
        }
    }
}
