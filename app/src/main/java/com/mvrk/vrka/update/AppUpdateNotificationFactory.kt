package com.mvrk.vrka.update

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ForegroundInfo
import com.mvrk.vrka.LocaleHelper
import com.mvrk.vrka.MainActivity
import com.mvrk.vrka.R

internal object AppUpdateNotificationFactory {
    const val CHANNEL_ID = "app_update_downloads"
    const val DOWNLOAD_NOTIFICATION_ID = 50_201
    const val READY_NOTIFICATION_ID = 50_202

    fun readyMessage(context: Context, version: String): String =
        LocaleHelper.localizedContext(context).getString(R.string.app_update_ready_message, version)
    fun readyMessage(version: String): String = "VRKA Android $version is ready to install."

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val localized = LocaleHelper.localizedContext(context)
        val manager = localized.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                localized.getString(R.string.app_update_notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = localized.getString(R.string.app_update_notification_channel_description)
            },
        )
    }

    fun foregroundInfo(context: Context, version: String, progress: Int): ForegroundInfo {
        val localized = LocaleHelper.localizedContext(context)
        createChannel(localized)
        val notification = NotificationCompat.Builder(localized, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(localized, R.color.vrka_purple))
            .setContentTitle(localized.getString(R.string.app_name))
            .setContentText(localized.getString(R.string.app_update_downloading, version))
            .setProgress(100, progress.coerceIn(0, 100), false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openUpdatePendingIntent(localized))
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                DOWNLOAD_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(DOWNLOAD_NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("MissingPermission")
    fun notifyReady(context: Context, version: String) {
        val localized = LocaleHelper.localizedContext(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(localized, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        createChannel(localized)
        val notification: Notification = NotificationCompat.Builder(localized, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(localized, R.color.vrka_purple))
            .setContentTitle(localized.getString(R.string.app_update_ready_title))
            .setContentText(readyMessage(localized, version))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(openUpdatePendingIntent(localized))
            .build()
        runCatching {
            NotificationManagerCompat.from(localized).notify(READY_NOTIFICATION_ID, notification)
        }
    }

    private fun openUpdatePendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_APP_UPDATE
            putExtra(MainActivity.EXTRA_OPEN_APP_UPDATE, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            READY_NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
