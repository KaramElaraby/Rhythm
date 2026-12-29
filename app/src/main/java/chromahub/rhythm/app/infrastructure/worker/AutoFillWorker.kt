/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.worker

import android.app.Application
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import chromahub.rhythm.app.features.local.data.repository.MusicRepository
import chromahub.rhythm.app.features.local.data.tags.GenreAutoTagger
import chromahub.rhythm.app.features.local.presentation.viewmodel.LibraryNotificationManager
import chromahub.rhythm.app.shared.data.model.AppSettings

/**
 * Runs the fill-in pass outside the app, so closing the app does not stop it.
 *
 * WorkManager keeps the work across the app being backgrounded or swiped away, retries it after a
 * process death, and starts it again when the network comes back. It is enqueued as unique work
 * with KEEP, so a second pass can never run on top of a running one, and the pass skips anything
 * already filled, which is what makes a restart resume rather than repeat.
 */
class AutoFillWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val UNIQUE_WORK = "musik-auto-fill"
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

        val songs = runCatching {
            MusicRepository(applicationContext).loadSongs()
        }.getOrDefault(emptyList())
        if (songs.isEmpty()) return Result.success()

        val notifications = runCatching {
            LibraryNotificationManager(applicationContext as Application)
        }.getOrNull()

        var lastShown = 0
        val result = tagger.runPass(songs) { done, total ->
            if (done - lastShown >= 5 || done == total) {
                lastShown = done
                runCatching {
                    notifications?.showOperationProgressNotification(
                        notificationId = NOTIFICATION_ID,
                        title = "Filling in missing details",
                        content = "Filling $done of $total",
                        progress = done,
                        max = total,
                        indeterminate = total <= 0
                    )
                }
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
}
