/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import chromahub.rhythm.app.activities.MainActivity
import chromahub.rhythm.app.R
import chromahub.rhythm.app.features.local.data.repository.MusicRepository
import chromahub.rhythm.app.features.local.data.tags.GenreAutoTagger
import chromahub.rhythm.app.shared.data.model.AppSettings

/**
 * Runs the fill-in pass outside the app, so closing the app does not stop it.
 *
 * WorkManager keeps this alive across the app being backgrounded or swiped away, retries it after
 * a process death, and starts it again when the network comes back. It is enqueued as unique work
 * with KEEP, so a second pass can never run on top of a running one, and the pass itself skips
 * anything already filled, which is what makes a restart resume rather than repeat.
 */
class AutoFillWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val UNIQUE_WORK = "musik-auto-fill"
        private const val CHANNEL_ID = "musik_auto_fill"
        private const val NOTIFICATION_ID = 4711

        /** Ask for a pass. Does nothing if one is already queued or running. */
        fun enqueue(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<AutoFillWorker>()
                .setConstraints(constraints)
                .build()
            runCatching {
                WorkManager.getInstance(context)
                    .enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.KEEP, request)
            }
        }
    }

    override suspend fun doWork(): Result {
        val settings = AppSettings.getInstance(applicationContext)
        if (!settings.autoFillEnabled.value) return Result.success()

        val tagger = GenreAutoTagger(applicationContext, settings)
        if (!tagger.hasWritableTree()) {
            settings.setAutoFillReport(
                "Last pass did nothing: the folder permission is missing - pick your music folder again in Media Scan"
            )
            return Result.success()
        }

        setForeground(foregroundInfo(0, 0))

        val songs = runCatching {
            MusicRepository(applicationContext).loadSongs()
        }.getOrDefault(emptyList())

        if (songs.isEmpty()) return Result.success()

        var lastShown = 0
        val result = tagger.runPass(songs) { done, total ->
            if (done - lastShown >= 5 || done == total) {
                lastShown = done
                runCatching { setForegroundAsync(foregroundInfo(done, total)) }
            }
        }

        val report = when {
            result.written > 0 ->
                "Last pass: ${result.genres} genres, ${result.lyrics} lyrics, ${result.art} covers, ${result.skipped} skipped"
            result.reason != null -> "Last pass did nothing: ${result.reason}"
            else -> "Last pass found no matches (${result.skipped} tracks had nothing on LRCLib or MusicBrainz)"
        }
        settings.setAutoFillReport(report)
        return Result.success()
    }

    private fun foregroundInfo(done: Int, total: Int): ForegroundInfo {
        ensureChannel()
        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(applicationContext.getString(R.string.auto_fill_notification_title))
            .setContentText(
                if (total > 0) {
                    applicationContext.getString(R.string.auto_fill_notification_progress, done, total)
                } else {
                    applicationContext.getString(R.string.auto_fill_notification_starting)
                }
            )
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .setProgress(if (total > 0) total else 0, done, total == 0)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            applicationContext.getString(R.string.auto_fill_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = applicationContext.getString(R.string.auto_fill_channel_desc)
            setShowBadge(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }
}
