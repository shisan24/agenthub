package com.tangxy.agenthub.notify

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

enum class NotificationPermissionStatus(val label: String) {
    ALLOWED("已开启"),
    NOT_GRANTED("未开启"),
    SYSTEM_OFF("系统已关闭"),
}

data class NotificationPermissionState(
    val status: NotificationPermissionStatus,
    val runtimeGranted: Boolean,
    val appEnabled: Boolean,
    val canRequest: Boolean,
    val needsSettings: Boolean,
)

/** Reads the notification permission state (runtime permission + app-level toggle). */
object NotificationPermission {

    fun read(context: Context): NotificationPermissionState {
        val appEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                return NotificationPermissionState(
                    status = NotificationPermissionStatus.NOT_GRANTED,
                    runtimeGranted = false,
                    appEnabled = appEnabled,
                    canRequest = true,
                    needsSettings = true,
                )
            }
            if (!appEnabled) {
                return NotificationPermissionState(
                    status = NotificationPermissionStatus.SYSTEM_OFF,
                    runtimeGranted = true,
                    appEnabled = false,
                    canRequest = false,
                    needsSettings = true,
                )
            }
            return NotificationPermissionState(
                status = NotificationPermissionStatus.ALLOWED,
                runtimeGranted = true,
                appEnabled = true,
                canRequest = false,
                needsSettings = false,
            )
        }
        return if (appEnabled) {
            NotificationPermissionState(
                status = NotificationPermissionStatus.ALLOWED,
                runtimeGranted = true,
                appEnabled = true,
                canRequest = false,
                needsSettings = false,
            )
        } else {
            NotificationPermissionState(
                status = NotificationPermissionStatus.SYSTEM_OFF,
                runtimeGranted = true,
                appEnabled = false,
                canRequest = false,
                needsSettings = true,
            )
        }
    }

    fun openSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }
}
