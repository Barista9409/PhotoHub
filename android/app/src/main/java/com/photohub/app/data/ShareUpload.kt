package com.photohub.app.data

import android.content.Context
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
                   val shared: Boolean = false, val sent: List<String> = emptyList())

    private val json = Json { ignoreUnknownKeys = true }

    fun dir(ctx: Context) = File(ctx.filesDir, "share").apply { mkdirs() }

    /** Copies the files and starts the worker; returns how many could be read. */
    fun enqueue(ctx: Context, uris: List<Uri>, albumId: Long?, name: String, shared: Boolean, nameOf: (Uri) -> String?): Int {
        val id = UUID.randomUUID().toString()
        val folder = File(dir(ctx), id).apply { mkdirs() }
        val files = mutableListOf<String>(); val names = mutableListOf<String>()
        uris.forEachIndexed { i, u ->
            try {
                val mime = ctx.contentResolver.getType(u)
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime ?: "") ?: "jpg"
                val nm = nameOf(u)?.takeIf { it.contains('.') } ?: "shared_${System.currentTimeMillis()}_$i.$ext"
                val f = File(folder, "$i-$nm")
                ctx.contentResolver.openInputStream(u)?.use { inp -> f.outputStream().use { inp.copyTo(it) } } ?: return@forEachIndexed
                files += f.absolutePath; names += nm
            } catch (e: Exception) { AppLog.error("共有された写真の読み込み", e) }
        }
        if (files.isEmpty()) { folder.deleteRecursively(); return 0 }
        File(folder, "job.json").writeText(json.encodeToString(Job(files, names, albumId, name, shared)))
        WorkManager.getInstance(ctx).enqueueUniqueWork("share-$id", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ShareUploadWorker>()
                .setInputData(workDataOf("job" to folder.absolutePath))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build())
        return files.size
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
    override suspend fun doWork(): Result {
        val app = applicationContext as PhotoHubApp
        val folder = File(inputData.getString("job") ?: return Result.failure())
        if (!folder.exists()) return Result.success()
        var job = ShareUpload.read(folder)
        val base = app.net.baseUrl() ?: return Result.retry()
        val client = app.net.client(app.token).newBuilder().readTimeout(10, TimeUnit.MINUTES).writeTimeout(10, TimeUnit.MINUTES).build()
        val hashes = mutableListOf<String>()
        for ((i, path) in job.files.withIndex()) {
            val f = File(path)
            if (!f.exists()) continue
            val fh = ShareUpload.sha256(f)
            hashes += fh
            if (fh in job.sent) continue
            val req = Request.Builder().url("$base/api/upload")
                .header("X-File-Hash", fh).header("X-File-Name", URLEncoder.encode(job.names[i], "UTF-8"))
                .header("X-Device", URLEncoder.encode(deviceName(app), "UTF-8"))
                .header("X-Rel-Path", URLEncoder.encode("共有された写真/", "UTF-8"))
                .header("X-Taken-At", f.lastModified().toString())
                .post(f.asRequestBody("application/octet-stream".toMediaType())).build()
            val ok = try { client.newCall(req).execute().use { it.isSuccessful } } catch (e: Exception) { AppLog.error("共有された写真の送信", e); false }
            if (!ok) return Result.retry()
            job = job.copy(sent = job.sent + fh)
            ShareUpload.write(folder, job)   // a retry does not send it again
        }
        return try {
            app.net.api()!!.albumFiles(com.photohub.app.data.api.AlbumFilesBody(hashes, job.albumId, job.name, job.shared))
            folder.deleteRecursively()
            SyncWorker.runNow(app, light = true)
            Result.success()
        } catch (e: Exception) { AppLog.error("共有された写真のアルバム", e); Result.retry() }
    }
}
