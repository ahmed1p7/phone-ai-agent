package com.eiko.app

/**
 * تفاصيل التحديث الجديد الموجود على القناة.
 */
data class UpdateInfo(
    val versionName: String,
    val versionCode: Int,
    val notes: String,
    val apkUrl: String,
    val apkSize: Long,
    val releaseUrl: String
)
