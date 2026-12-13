package com.photohub.app.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.photohub.app.PhotoHubApp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Once a day, on the administrator's phone: the family's error record (from the Synology, which only the
 * home network / Tailscale can reach) goes to「PhotoHub-エラーの記録.txt」in the administrator's Google Drive,
 * where the weekly Claude task reads it, finds the causes and improves PhotoHub.
 * Each item comes with its latest occurrences in full (which phone, which version, the message).
 */
class LogExportWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as PhotoHubApp
        if (!app.prefs.current().backupDrive) return Result.success()   // Drive not connected on this phone
        val api = app.net.api() ?: return Result.retry()
        return try {
            if (api.me().admin != true) return Result.success()
            val d = api.logSummary(7)
            val text = buildString {
                append("PhotoHub エラーの記録（自動で書き出し ${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))}）\n\n")
                append(com.photohub.app.ui.asText(d))
                append("\n\n===== くわしい内容（項目ごとに新しい順・最大5件） =====\n")
                for (what in (d.stops.map { it.what } + d.errors.take(15).map { it.what })) {
                    val items = try { api.logDetail(what, 7).items.take(5) } catch (_: Exception) { emptyList() }
                    append("\n--- $what\n")
                    items.forEach { append("${java.time.Instant.ofEpochMilli(it.at)}・${it.device}・v${it.version}\n${it.msg.take(1500)}\n\n") }
                }
            }
            val token = app.drive.token() ?: return Result.success()
            app.drive.putText(token, "PhotoHub-エラーの記録.txt", text, "error_record")
            Result.success()
        } catch (e: Exception) {
            if (e !is kotlinx.coroutines.CancellationException) AppLog.error("エラーの記録の書き出し", e)
            Result.retry()
        }
    }

    companion object {
        /** Now (the button on エラーの記録), not waiting for the daily run. */
        fun runNow(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork("photohub-log-export-now", androidx.work.ExistingWorkPolicy.REPLACE,
                androidx.work.OneTimeWorkRequestBuilder<LogExportWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        }

        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("photohub-log-export", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<LogExportWorker>(24, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        }
    }
}
