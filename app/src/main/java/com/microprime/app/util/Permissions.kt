package com.microprime.app.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Проверка и запрос «особых» разрешений Android.
 *
 * Часть разрешений выдаётся только через системные экраны настроек:
 *  - «Поверх других окон»  -> Settings.ACTION_MANAGE_OVERLAY_PERMISSION
 *  - «Доступ ко всем файлам» -> Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
 *  - «Данные об использовании» -> Settings.ACTION_USAGE_ACCESS_SETTINGS
 */
object Permissions {

    /** Разрешение «отображать поверх других приложений». */
    fun canDrawOverlays(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }

    /** Открывает экран настроек для выдачи права на оверлей. */
    fun overlaySettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )

    /** Доступ ко всем файлам. */
    fun hasAllFilesAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment_AllFiles.isGranted(context)
        } else {
            true
        }

    /** Открывает экран настроек для выдачи доступа ко всем файлам. */
    fun allFilesSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )

    /** Доступ к данным об использовании (нужно, чтобы знать текущее приложение). */
    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
        val mode = appOps.unsafeCheckOpNoThrow(
            android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(),
            context.packageName
        )
        return mode == android.app.AppOpsManager.MODE_ALLOWED
    }

    /** Открывает экран настроек для выдачи доступа к данным об использовании. */
    fun usageAccessSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)

    /** Открывает экран настроек приложения (для микрофона и т.п.). */
    fun appSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )

    /** Открывает экран настроек приложения во вкладке разрешений. */
    fun appPermissionsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${context.packageName}"))

    /** Открывает стандартный диалог запроса микрофона (API 23+). */
    fun requestPermissionIntent(permission: String): Intent =
        Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:"))
            .putExtra("permission", permission)
}

/** Обёртка над Environment.isExternalStorageManager() (API 30+). */
private object Environment_AllFiles {
    fun isGranted(context: Context): Boolean =
        try {
            android.os.Environment.isExternalStorageManager()
        } catch (t: Throwable) {
            false
        }
}
