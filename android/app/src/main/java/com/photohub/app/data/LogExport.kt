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
        val st = LogExportState(app)
        // Drive not connected on this phone: nothing to do (asked again after a day, see runIfDue)
        if (!app.prefs.current().backupDrive) { st.skip("このスマホはドライブにつながっていません", DAY_MS); return Result.success() }
        val api = app.net.api() ?: run { st.tried("Synologyにつながりません"); return Result.retry() }
        return try {
            if (api.me().admin != true) { st.skip("管理者のスマホではありません", 7 * DAY_MS); return Result.success() }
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
        const val DAY_MS = 24 * 60 * 60 * 1000L
        private const val NOW = "photohub-log-export-now"

        /**
         * True when the record should go to Drive again outside the daily run: the last good export is about
         * a day old (23 h, so the daily run at the usual hour is not doubled), nothing was tried in the last
         * hour (the worker itself retries while the Synology cannot be reached), and this phone is not one
         * that was found to have nothing to export (not the administrator / no Drive) a short while ago.
         */
        fun exportDue(now: Long, lastOk: Long, lastTry: Long, skipUntil: Long,
                      gapMs: Long = 23 * 60 * 60 * 1000L, retryGapMs: Long = 60 * 60 * 1000L): Boolean =
            now >= skipUntil && (lastOk == 0L || now - lastOk >= gapMs) && (lastTry == 0L || now - lastTry >= retryGapMs)

        /**
         * Catch-up for the daily run: Android can hold a periodic job back for days (battery saving, the
         * Synology not reachable at that hour). Called when the app comes to the front and after each
         * backup run, so the record still reaches Drive about once a day.
         */
        fun runIfDue(ctx: Context) {
            val st = LogExportState(ctx)
            if (!exportDue(System.currentTimeMillis(), st.okAt, st.tryAt, st.skipUntil)) return
            WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, androidx.work.ExistingWorkPolicy.KEEP,
                androidx.work.OneTimeWorkRequestBuilder<LogExportWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        }

        /** Now (the button on エラーの記録), not waiting for the daily run. */
        fun runNow(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, androidx.work.ExistingWorkPolicy.REPLACE,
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

/**
 * When the error record last reached Drive from this phone, and why the last try did not (shown on the
 * エラーの記録 screen, so a stopped export is seen instead of silently missing).
 */
class LogExportState(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("photohub_log_export", Context.MODE_PRIVATE)
    val okAt: Long get() = p.getLong("ok_at", 0L)
    val tryAt: Long get() = p.getLong("try_at", 0L)
    val skipUntil: Long get() = p.getLong("skip_until", 0L)
    /** Why the last try (after the last good export) did not write, or null. */
    val why: String? get() = p.getString("why", null)?.takeIf { tryAt > okAt }

    fun ok() { val now = System.currentTimeMillis(); p.edit().putLong("ok_at", now).putLong("try_at", now).remove("why").putLong("skip_until", 0L).apply() }
    fun tried(why: String) { p.edit().putLong("try_at", System.currentTimeMillis()).putString("why", why).apply() }
    fun skip(why: String, forMs: Long) { val now = System.currentTimeMillis()
        p.edit().putLong("try_at", now).putString("why", why).putLong("skip_until", now + forMs).apply() }
}
