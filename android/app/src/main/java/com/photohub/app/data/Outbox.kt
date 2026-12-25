package com.photohub.app.data

import android.content.Context
import android.widget.Toast
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.photohub.app.PhotoHubApp
import com.photohub.app.data.api.AlbumMergeBody
import com.photohub.app.data.api.AlbumNameBody
import com.photohub.app.data.api.FavoriteBody
import com.photohub.app.data.api.HashesBody
import com.photohub.app.data.api.MemoBody
import com.photohub.app.data.api.MoveBody
import com.photohub.app.data.api.PhotoHubApi
import com.photohub.app.data.api.RotateBody
import com.photohub.app.data.api.SetDateBody
import com.photohub.app.data.db.AlbumMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Changes feel instant: the phone's own copy of the library changes at once (the screen follows it), and
 * the Synology is told in the background, in order. The list of what is still to send is kept in a file,
 * so it survives the app closing or no connection (sent when the Synology can be reached again).
 * Only when the Synology refuses a change is it put back (the next sync brings its state again).
 */
object Outbox {
    @Serializable sealed class Op { abstract val what: String }
    @Serializable @SerialName("trash") data class Trash(val hashes: List<String>, override val what: String = "削除") : Op()
    @Serializable @SerialName("restore") data class Restore(val hashes: List<String>, override val what: String = "ゴミ箱から戻す") : Op()
    @Serializable @SerialName("album_add") data class AlbumAdd(val id: Long, val hashes: List<String>, override val what: String = "アルバムに追加") : Op()
    @Serializable @SerialName("album_remove") data class AlbumRemove(val id: Long, val hashes: List<String>, override val what: String = "アルバムから外す") : Op()
    @Serializable @SerialName("album_rename") data class AlbumRename(val id: Long, val name: String, override val what: String = "アルバムの名前を変える") : Op()
    @Serializable @SerialName("album_delete") data class AlbumDelete(val ids: List<Long>, override val what: String = "アルバムを削除") : Op()
    @Serializable @SerialName("album_merge") data class AlbumMerge(val ids: List<Long>, val name: String, override val what: String = "アルバムをまとめる") : Op()
    @Serializable @SerialName("set_date") data class SetDate(val hashes: List<String>, val day: String, override val what: String = "日付を変える") : Op()
    @Serializable @SerialName("space") data class Space(val hashes: List<String>, val toFamily: Boolean, val how: String, override val what: String = "ファミリー／マイフォトへ") : Op()
    @Serializable @SerialName("rotate") data class Rotate(val hashes: List<String>, val degrees: Int, override val what: String = "回転") : Op()
    @Serializable @SerialName("memo") data class Memo(val hash: String, val text: String, override val what: String = "メモ") : Op()

    private val json = Json { ignoreUnknownKeys = true; classDiscriminator = "type" }
    private val lock = Mutex()
    private var file: File? = null
    private val ops = mutableListOf<Op>()

    private val _pending = MutableStateFlow(0)
    /** How many changes are still to be sent (shown in Settings). */
    val pending: StateFlow<Int> = _pending

    fun init(ctx: Context) {
        val f = File(ctx.filesDir, "outbox.json")
        file = f
        val list = try { if (f.exists()) json.decodeFromString<List<Op>>(f.readText()) else emptyList() }
                   catch (e: Exception) { AppLog.error("未送信の操作の読み込み", e); emptyList() }
        synchronized(ops) { ops.clear(); ops.addAll(list) }
        _pending.value = list.size
        if (list.isNotEmpty()) OutboxWorker.runNow(ctx)
    }

    private fun save() {   // called holding ops
        val f = file ?: return
        val snapshot = ops.toList()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(json.encodeToString(snapshot))
        tmp.renameTo(f)
        _pending.value = snapshot.size
    }

    /** Changes the phone's copy now and queues the change for the Synology (returns once it is queued). */
    suspend fun add(app: PhotoHubApp, op: Op) = withContext(Dispatchers.IO) {
        try { DbBusy.during { applyLocal(app, op) } } catch (e: Exception) { AppLog.error("操作をスマホに反映", e) }
        synchronized(ops) { ops.add(op); save() }   // never waits for a send that is under way
        app.scope.launch(Dispatchers.IO) { flush(app) }   // straight away when the Synology answers
        OutboxWorker.runNow(app)                          // and again later if it does not
    }

    /** Sends what is queued, oldest first. True when nothing is left. */
    suspend fun flush(app: PhotoHubApp): Boolean = lock.withLock {
        withContext(Dispatchers.IO) {
            var sent = 0
            while (true) {
                val op = synchronized(ops) { ops.firstOrNull() } ?: break
                val api = app.net.api() ?: return@withContext false
                try {
                    send(api, op)
                    sent++
                } catch (e: retrofit2.HttpException) {
                    if (e.code() in 400..499 && e.code() != 408 && e.code() != 429) refused(app, op, "HTTP ${e.code()}")
                    else { AppLog.error("未送信の操作（${op.what}）", e); return@withContext false }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    return@withContext false   // no connection: try again later, in the same order
                }
                synchronized(ops) { ops.remove(op); save() }
            }
            if (sent > 0) SyncWorker.runNow(app, light = true)   // the Synology's own result (new ids, files moved...)
            true
        }
    }

    private suspend fun refused(app: PhotoHubApp, op: Op, why: String) {
        AppLog.error("Synologyが断った操作（${op.what}）", RuntimeException(why))
        // put the phone's copy back: the album list again, and for photos the whole list once more
        app.delta.setString("albums_tag", "")
        if (op !is AlbumRename && op !is AlbumDelete && op !is Restore) app.prefs.setCursor(0)
        withContext(Dispatchers.Main) {
            Toast.makeText(app, "Synologyで「${op.what}」ができませんでした（$why）。元に戻します", Toast.LENGTH_LONG).show()
        }
    }

    private suspend fun send(api: PhotoHubApi, op: Op) {
        when (op) {
            is Trash -> op.hashes.chunked(500).forEach { api.deleteMedia(HashesBody(it)) }
            is Restore -> op.hashes.chunked(500).forEach { api.restore(HashesBody(it)) }
            is AlbumAdd -> api.addToAlbum(op.id, HashesBody(op.hashes))
            is AlbumRemove -> api.removeFromAlbum(op.id, HashesBody(op.hashes))
            is AlbumRename -> api.renameAlbum(op.id, AlbumNameBody(op.name))
            is AlbumDelete -> op.ids.forEach { id ->
                try { api.deleteAlbum(id) } catch (e: retrofit2.HttpException) { if (e.code() != 404) throw e }   // gone already
            }
            is AlbumMerge -> api.mergeAlbums(AlbumMergeBody(op.ids, op.name))
            is SetDate -> api.setDate(SetDateBody(op.hashes, op.day))
            is Space -> {
                val to = if (op.toFamily) "shared" else "mine"
                when (op.how) {
                    "SHARE" -> api.familyShare(FavoriteBody(op.hashes, true))
                    "COPY" -> api.copyMedia(MoveBody(op.hashes, to))
                    else -> {
                        api.moveMedia(MoveBody(op.hashes, to))
                        // a photo that was only shared (not moved) goes back to being just mine
                        if (!op.toFamily) api.familyShare(FavoriteBody(op.hashes, false))
                    }
                }
            }
            is Rotate -> api.rotate(RotateBody(op.hashes, op.degrees))
            is Memo -> api.setMemo(op.hash, MemoBody(op.text))
        }
    }

    /** What the phone shows at once. */
    private suspend fun applyLocal(app: PhotoHubApp, op: Op) {
        val dao = app.db.media()
        when (op) {
            is Trash -> op.hashes.chunked(500).forEach { dao.clearAlbumLinks(it); dao.deleteRemote(it) }
            is Restore -> {}   // the trash screen takes them off its list; the next sync brings them back
            is AlbumAdd -> { dao.insertAlbumLinks(op.hashes.map { AlbumMedia(op.id, it) }); dao.touchAlbum(op.id) }
            is AlbumRemove -> { op.hashes.chunked(500).forEach { dao.removeAlbumLinks(op.id, it) }; dao.touchAlbum(op.id) }
            is AlbumRename -> { dao.renameAlbumLocal(op.id, op.name); dao.touchAlbum(op.id) }
            is AlbumDelete -> dao.deleteAlbumsLocal(op.ids)
            is AlbumMerge -> {
                val target = op.ids.first()
                val others = op.ids.drop(1)
                dao.insertAlbumLinks(dao.albumHashes(others).map { AlbumMedia(target, it) })
                dao.deleteAlbumsLocal(others)
                if (op.name.isNotBlank()) dao.renameAlbumLocal(target, op.name)
                dao.touchAlbum(target)
            }
            is SetDate -> {}   // the Synology rewrites the date in the file; the next sync brings it
            is Space -> when {
                op.how == "SHARE" -> dao.setSpace(op.hashes, "mine", "minefam")
                op.how == "MOVE" && op.toFamily -> { dao.setSpace(op.hashes, "mine", "shared"); dao.setSpace(op.hashes, "minefam", "shared") }
                op.how == "MOVE" -> { dao.setSpace(op.hashes, "shared", "mine"); dao.setSpace(op.hashes, "minefam", "mine") }
                else -> {}     // a copy is a new photo: it comes with the next sync
            }
            is Rotate -> {
                val now = dao.remoteByHashes(op.hashes).filter { it.kind != "video" }
                    .associate { it.hash to ((it.rot + op.degrees) % 360 + 360) % 360 }
                now.forEach { (h, r) -> dao.setRot(h, r) }
                com.photohub.app.ui.UiState.rots.value = com.photohub.app.ui.UiState.rots.value + now
            }
            is Memo -> dao.setDescription(op.hash, op.text.trim().ifBlank { null })
        }
    }
}

/** Sends the queued changes when the phone has a connection (and again later, if the Synology did not answer). */
class OutboxWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as PhotoHubApp
        if (!app.prefs.current().configured) return Result.success()
        return if (Outbox.flush(app)) Result.success() else Result.retry()
    }

    companion object {
        fun runNow(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<OutboxWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("outbox", ExistingWorkPolicy.KEEP, req)
        }
    }
}
