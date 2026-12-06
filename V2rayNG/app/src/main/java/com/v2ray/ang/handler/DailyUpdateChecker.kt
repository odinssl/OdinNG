package com.v2ray.ang.handler

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager as AndroidNotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteWorkManager
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.ui.mobile.CheckUpdateActivity
import com.v2ray.ang.util.LogUtil
import java.util.concurrent.TimeUnit

object DailyUpdateChecker {
    private const val UPDATE_CHANNEL_ID = "ODIN_APP_UPDATE_CHANNEL"
    private const val UPDATE_NOTIFICATION_ID = 2001
    private const val UPDATE_PENDING_INTENT_REQUEST_CODE = 2001

    /**
     * Schedules a periodic daily background update check (every 24 hours when connected).
     */
    fun schedule(context: Context = AngApplication.application) {
        runCatching {
            val request = PeriodicWorkRequestBuilder<DailyUpdateWorker>(24, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setInitialDelay(15, TimeUnit.MINUTES)
                .addTag(AppConfig.APP_UPDATE_CHECK_TASK_NAME)
                .build()

            RemoteWorkManager.getInstance(context).enqueueUniquePeriodicWork(
                AppConfig.APP_UPDATE_CHECK_TASK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            LogUtil.i(AppConfig.TAG, "DailyUpdateChecker: scheduled 24h periodic update check")
        }.onFailure {
            LogUtil.e(AppConfig.TAG, "DailyUpdateChecker: failed to schedule periodic update check", it)
        }
    }

    private fun showUpdateNotification(context: Context, version: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val compatManager = NotificationManagerCompat.from(context)
        if (!compatManager.areNotificationsEnabled()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val sysManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? AndroidNotificationManager
            val channel = NotificationChannel(
                UPDATE_CHANNEL_ID,
                context.getString(R.string.update_notification_channel_name),
                AndroidNotificationManager.IMPORTANCE_DEFAULT
            )
            sysManager?.createNotificationChannel(channel)
        }

        val intent = Intent(context, CheckUpdateActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            UPDATE_PENDING_INTENT_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle(context.getString(R.string.update_notification_title, version))
            .setContentText(context.getString(R.string.update_notification_body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        runCatching {
            compatManager.notify(UPDATE_NOTIFICATION_ID, notification)
        }.onFailure {
            LogUtil.e(AppConfig.TAG, "DailyUpdateChecker: failed to post update notification", it)
        }
    }

    class DailyUpdateWorker(
        context: Context,
        params: WorkerParameters
    ) : CoroutineWorker(context, params) {

        override suspend fun doWork(): Result {
            return try {
                val result = UpdateCheckerManager.checkForUpdate()
                val latestVersion = result.latestVersion?.trim().orEmpty()
                if (result.hasUpdate && latestVersion.isNotEmpty()) {
                    val lastNotified = MmkvManager.decodeSettingsString(AppConfig.PREF_LAST_NOTIFIED_UPDATE_VERSION)
                    if (lastNotified != latestVersion) {
                        MmkvManager.encodeSettings(AppConfig.PREF_LAST_NOTIFIED_UPDATE_VERSION, latestVersion)
                        showUpdateNotification(applicationContext, latestVersion)
                    }
                }
                Result.success()
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "DailyUpdateWorker failed", e)
                Result.retry()
            }
        }
    }
}
