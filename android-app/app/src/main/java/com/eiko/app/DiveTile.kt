package com.eiko.app

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Eiko-Dive القسم 1 — لوحة الإعدادات السريعة (Quick Settings Tile):
 * تبديل الاستماع الدائم «يا إيكو» من سحب الإعدادات — بفتح التطبيق.
 * نفس منطق الزر العائم: يفحص الصلاحيات ثم يبدأ/يوقف WakeWordService.
 * محلي 100%: اللوحة زر فقط لا يرسل شيئاً لأي خادم.
 */
class DiveTile : TileService() {

    override fun onStartListening() {
        updateTile()
    }

    override fun onClick() {
        val ctx = applicationContext
        OverlayOrb.toggleListening(ctx)
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        tile.state = if (WakeWordService.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = getString(R.string.tile_dive_subtitle)
        tile.updateTile()
    }
}
