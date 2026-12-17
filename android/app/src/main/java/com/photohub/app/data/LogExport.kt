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
 * Once a day, on the administrator's phone, and only when something new went wrong since the last export: the family's error record (from the Synology, which only the
 * home network / Tailscale can reach) goes to「PhotoHub-エラーの記録.txt」in the administrator's Google Drive,
 * where the weekly Claude task reads it, finds the causes and improves PhotoHub.
 * Each item comes with its latest occurrences in full (which phone, which version, the message).
 */
class LogExportWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as PhotoHubApp
        val st = LogExportState(app)
        if (!app.prefs.current().backupDrive) return Result.success()   // Drive not connected on this phone
        val api = app.net.api() ?: run { st.tried("Synologyにつながりません"); return Result.retry() }
        return try {
            if (api.me().admin != true) return Result.success()
            val d = api.logSummary(7)
            val newest = (d.stops.map { it.last } + d.errors.map { it.last }).maxOrNull() ?: 0L
            if (!inputData.getBoolean(MANUAL, false) && !hasNew(newest, st.okAt)) { st.quiet(); return Result.success() }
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
            val token = app.drive.token() ?: run { st.tried("ドライブの許可がありません（設定でドライブをつなぎ直してください）"); return Result.success() }
            app.drive.putText(token, "PhotoHub-エラーの記録.txt", text, "error_record")
            st.ok()
            Result.success()
        } catch (e: Exception) {
            if (e !is kotlinx.coroutines.CancellationException) {
                AppLog.error("エラーの記録の書き出し", e)
                st.tried("書き出せませんでした（${e.message?.take(100) ?: e.javaClass.simpleName}）")
            }
            Result.retry()
        }
    }

    companion object {
        private const val NOW = "photohub-log-export-now"
        private const val MANUAL = "manual"

        /**
         * The daily run writes only when something new went wrong since the last time the record reached
         * Drive (a stop or an error newer than that), so a quiet day sends nothing. The button always writes.
         */
        fun hasNew(newest: Long, lastOk: Long): Boolean = newest > 0L && newest > lastOk

        /** Now (the button on エラーの記録), not waiting for the daily run. */
        fun runNow(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, androidx.work.ExistingWorkPolicy.REPLACE,
                androidx.work.OneTimeWorkRequestBuilder<LogExportWorker>()
                    .setInputData(androidx.work.workDataOf(MANUAL to true))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        }

        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("photohub-log-export", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<LogExportWorker>(24, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        }
    }
}

/**
 * When the error record last reached Drive from this phone, when the daily run last found nothing new,
 * and why the last try did not write (shown on the エラーの記録 screen, so a stopped export is seen).
 */
class LogExportState(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("photohub_log_export", Context.MODE_PRIVATE)
    val okAt: Long get() = p.getLong("ok_at", 0L)
    val quietAt: Long get() = p.getLong("quiet_at", 0L)
    val tryAt: Long get() = p.getLong("try_at", 0L)
    /** Why the last try (after the last good export or quiet check) did not write, or null. */
    val why: String? get() = p.getString("why", null)?.takeIf { tryAt > maxOf(okAt, quietAt) }

    fun ok() { p.edit().putLong("ok_at", System.currentTimeMillis()).remove("why").apply() }
    fun quiet() { p.edit().putLong("quiet_at", System.currentTimeMillis()).remove("why").apply() }
    fun tried(why: String) { p.edit().putLong("try_at", System.currentTimeMillis()).putString("why", why).apply() }
}
