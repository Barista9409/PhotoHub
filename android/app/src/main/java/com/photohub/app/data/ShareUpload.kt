package com.photohub.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.photohub.app.PhotoHubApp
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Photos shared from another app: copied into the app's own folder (with the job: which album), then
 * [ShareUploadWorker] sends them to the Synology and asks for the album. Survives the app closing.
 */
object ShareUpload {
    @Serializable
    data class Job(val files: List<String>, val names: List<String>, val albumId: Long? = null, val name: String = "",
                   val shared: Boolean = false, val sent: List<String> = emptyList(),
                   /** what it is doing now, for 設定 →「共有から送った写真」 */
                   val status: String = "送る準備をしています", val error: String = "",
                   val hashes: List<String> = emptyList(), val inAlbum: Int = 0, val waiting: Int = -1,
                   val createdAt: Long = System.currentTimeMillis(), val done: Boolean = false, val checks: Int = 0,
                   /** saved in the phone's pictures (Pictures/PhotoHub): the usual backup sends them */
                   val inGallery: Boolean = false, val mediaIds: List<Long> = emptyList()) {
        val count get() = if (inGallery) mediaIds.size else files.size
    }

    data class Entry(val folder: File, val job: Job)

    /** Every share still going (or finished in the last day), newest first. */
    fun jobs(ctx: Context): List<Entry> = (dir(ctx).listFiles() ?: emptyArray()).mapNotNull { f ->
        try { Entry(f, read(f)) } catch (_: Exception) { null }
    }.filter { !it.job.done || System.currentTimeMillis() - it.job.createdAt < 86_400_000L }.sortedByDescending { it.job.createdAt }

    fun start(ctx: Context, folder: File, delayMinutes: Long = 0) {
        // a later check runs under its own name: replacing the running one would cancel it
        WorkManager.getInstance(ctx).enqueueUniqueWork("share-${folder.name}" + if (delayMinutes > 0) "-check" else "", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ShareUploadWorker>()
                .setInputData(workDataOf("job" to folder.absolutePath))
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build())
    }

    fun remove(folder: File) { folder.deleteRecursively() }

    private val json = Json { ignoreUnknownKeys = true }

    fun dir(ctx: Context) = File(ctx.filesDir, "share").apply { mkdirs() }

    /**
     * Saves the photos in the phone's pictures (Pictures/PhotoHub, videos in Movies/PhotoHub) - they show in
     * マイフォト at once and the usual backup sends them (even if that folder is not sent on its own) - and starts
     * the worker that asks the Synology for the album. Returns how many could be saved.
     */
    fun enqueue(ctx: Context, uris: List<Uri>, albumId: Long?, name: String, shared: Boolean, nameOf: (Uri) -> String?): Int {
        val id = UUID.randomUUID().toString()
        val folder = File(dir(ctx), id).apply { mkdirs() }
        val ids = mutableListOf<Long>(); val hashes = mutableListOf<String>(); val names = mutableListOf<String>()
        val cr = ctx.contentResolver
        uris.forEachIndexed { i, u ->
            try {
                val mime = cr.getType(u) ?: "image/jpeg"
                val video = mime.startsWith("video")
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: if (video) "mp4" else "jpg"
                val nm = nameOf(u)?.takeIf { it.contains('.') } ?: "shared_${System.currentTimeMillis()}_$i.$ext"
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, nm)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, if (video) "Movies/PhotoHub/" else "Pictures/PhotoHub/")
                    put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val collection = if (video) android.provider.MediaStore.Video.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
                                 else android.provider.MediaStore.Images.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val dest = cr.insert(collection, values) ?: return@forEachIndexed
                val md = MessageDigest.getInstance("SHA-256")
                val ok = cr.openInputStream(u)?.use { inp -> cr.openOutputStream(dest)?.use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) { val n = inp.read(buf); if (n < 0) break; md.update(buf, 0, n); out.write(buf, 0, n) }
                    true
                } } ?: false
                if (!ok) { cr.delete(dest, null, null); return@forEachIndexed }
                cr.update(dest, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                ids += android.content.ContentUris.parseId(dest)
                hashes += md.digest().joinToString("") { "%02x".format(it) }
                names += nm
            } catch (e: Exception) { AppLog.error("共有された写真の保存", e) }
        }
        if (ids.isEmpty()) { folder.deleteRecursively(); return 0 }
        write(folder, Job(emptyList(), names, albumId, name, shared, hashes = hashes, inGallery = true, mediaIds = ids,
            status = "スマホに保存しました。Synologyへ送っています"))
        // the usual backup sends them (also when Pictures/PhotoHub is a folder that is not sent on its own)
        BackupChoice.sendAnyway(ctx, ids)
        BackupWorker.runNow(ctx)
        start(ctx, folder)
        return ids.size
    }

    fun read(folder: File): Job = json.decodeFromString(File(folder, "job.json").readText())
    fun write(folder: File, job: Job) = File(folder, "job.json").writeText(json.encodeToString(job))

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { inp -> val buf = ByteArray(1 shl 16); while (true) { val n = inp.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

class ShareUploadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private fun save(folder: File, job: ShareUpload.Job): ShareUpload.Job { ShareUpload.write(folder, job); return job }

    override suspend fun doWork(): Result {
        val app = applicationContext as PhotoHubApp
        val folder = File(inputData.getString("job") ?: return Result.failure())
        if (!folder.exists()) return Result.success()
        var job = ShareUpload.read(folder)
        val label = job.name.ifBlank { "アルバム" }
        fun fail(status: String, error: String): Result {
            job = save(folder, job.copy(status = status, error = error))
            return if (runAttemptCount < 30) Result.retry() else Result.failure()
        }
        // the login of this phone (read here: started in the background, the app may not have loaded it yet)
        val token = app.prefs.current().token
        if (token.isBlank()) return fail("待っています", "ログインしていません。PhotoHub を開いてログインしてください")
        val base = app.net.baseUrl() ?: return fail("Synologyにつながるのを待っています", "Synologyにつながりません（家のWi-Fiか、外ではTailscaleを確かめてください）")
        val client = app.net.client(token).newBuilder().readTimeout(10, TimeUnit.MINUTES).writeTimeout(10, TimeUnit.MINUTES).build()
        if (!job.inGallery && !job.done && job.sent.size < job.files.size) {
            val hashes = job.hashes.toMutableList()
            for ((i, path) in job.files.withIndex()) {
                val f = File(path)
                val fh = hashes.getOrNull(i) ?: (if (f.exists()) ShareUpload.sha256(f) else "").also { hashes += it }
                if (fh.isEmpty() || fh in job.sent) continue
                job = save(folder, job.copy(status = "Synologyへ送っています ${job.sent.size} / ${job.files.size} 枚", hashes = hashes, error = ""))
                setProgress(workDataOf("done" to job.sent.size, "total" to job.files.size))
                val req = Request.Builder().url("$base/api/upload")
                    .header("X-File-Hash", fh).header("X-File-Name", URLEncoder.encode(job.names[i], "UTF-8"))
                    .header("X-Device", URLEncoder.encode(deviceName(app), "UTF-8"))
                    .header("X-Rel-Path", URLEncoder.encode("共有された写真/", "UTF-8"))
                    .header("X-Taken-At", f.lastModified().toString())
                    .post(f.asRequestBody("application/octet-stream".toMediaType())).build()
                val code = try { client.newCall(req).execute().use { it.code } } catch (e: Exception) {
                    AppLog.error("共有された写真の送信", e); return fail("送れませんでした。あとでもう一度送ります", "通信が切れました（${e.message}）")
                }
                if (code !in 200..299) return fail("送れませんでした。あとでもう一度送ります",
                    if (code == 401) "ログインが切れています。PhotoHub を開いてください" else "Synologyに断られました（HTTP $code）")
                job = save(folder, job.copy(sent = job.sent + fh, hashes = hashes))   // a retry does not send it again
            }
            job = save(folder, job.copy(hashes = hashes))
        }
        // the album: made / added to now; the photos the Synology has not got / filed yet go in when it has
        val r = try {
            app.net.api()!!.albumFiles(com.photohub.app.data.api.AlbumFilesBody(job.hashes.filter { it.isNotEmpty() }, job.albumId, job.name, job.shared))
        } catch (e: retrofit2.HttpException) {
            return fail("送りました。アルバムに入れるのを待っています",
                if (e.code() == 404) "Synology側が古い版です（新しい版に入れ替わると入ります）" else "アルバムを作れませんでした（HTTP ${e.code()}）")
        } catch (e: Exception) { return fail("送りました。アルバムに入れるのを待っています", "Synologyにつながりません") }
        val albumId = r["album_id"] ?: job.albumId
        val waiting = (r["waiting"] ?: 0L).toInt()
        val total = job.hashes.count { it.isNotEmpty() }
        job.files.forEach { File(it).delete() }   // sent: the copies are not needed any more
        job = save(folder, job.copy(albumId = albumId, waiting = waiting, inAlbum = total - waiting, error = "", checks = job.checks + 1,
            done = waiting == 0,
            status = if (waiting == 0) "「$label」に $total 枚入りました"
                     else if (job.inGallery && app.net.isMetered() && !app.prefs.current().backupOnMobile)
                         "スマホに保存しました。Wi-Fi につながったら Synology へ送ります（${total - waiting} / $total 枚がアルバムに入りました）"
                     else "Synologyへ送って整理しています（${total - waiting} / $total 枚がアルバムに入りました）"))
        SyncWorker.runNow(app, light = true)
        if (waiting == 0) {
            Updater.notify(app, "「$label」に $total 枚入りました", "PhotoHub で見られます",
                Intent(app, com.photohub.app.MainActivity::class.java), id = 4300 + (folder.name.hashCode() and 0xff))
            return Result.success()
        }
        // check again in a few minutes (the Synology files new photos every 5 minutes)
        if (job.checks < 60) ShareUpload.start(app, folder, delayMinutes = 3)
        else save(folder, job.copy(status = "Synologyの整理が終わっていません", error = "Synology の「取り込み」が止まっていないか、管理者に確かめてください"))
        return Result.success()
    }
}
