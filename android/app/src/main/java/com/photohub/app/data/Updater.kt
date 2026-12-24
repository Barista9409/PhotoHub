package com.photohub.app.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.photohub.app.MainActivity
import com.photohub.app.PhotoHubApp
import com.photohub.app.R
import com.photohub.app.BuildConfig
import com.photohub.app.data.api.AppRelease
import com.photohub.app.data.api.GhRelease
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * In-app updates from the GitHub repository's latest Release (public; no token needed).
 * The release carries photohub-<ver>.apk and photohub-<ver>.json (versionCode, sha256, notes).
 *
 * Safety: an APK is installed only if its SHA-256 matches the release manifest, its package name is
 * ours, its version is newer, and it is signed with the same key as the installed app.
 * Android itself refuses an update signed with a different key as well.
 */
class Updater(private val app: PhotoHubApp) {
    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val release: AppRelease) : State
        data class Downloading(val release: AppRelease, val percent: Int) : State
        data class Ready(val release: AppRelease, val file: File) : State
        data object Installing : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    val currentVersionCode: Long get() = pkgInfo(app.packageName)?.longVersionCode ?: 0
    val currentVersionName: String get() = pkgInfo(app.packageName)?.versionName ?: "?"

    private fun pkgInfo(name: String): PackageInfo? = try {
        app.packageManager.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES)
    } catch (e: PackageManager.NameNotFoundException) { null }

    /** Android asks once: "allow PhotoHub to install apps". */
    fun canInstall(): Boolean = app.packageManager.canRequestPackageInstalls()

    fun installPermissionIntent(): Intent =
        Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // Plain client: the NAS token is never sent to GitHub.
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
    private val json = Json { ignoreUnknownKeys = true }

    // small answers (version notes): give up after 15 seconds instead of hanging the screen
    private val quick by lazy { http.newBuilder().callTimeout(15, TimeUnit.SECONDS).build() }

    private fun get(url: String, accept: String? = null): String =
        quick.newCall(Request.Builder().url(url).apply { if (accept != null) header("Accept", accept) }.build()).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
            r.body!!.string()
        }

    data class Change(val version: String, val date: String, val notes: String)

    /** Every app version's notes, newest first (the GitHub releases; read only when the page opens). */
    suspend fun history(): List<Change> = withContext(Dispatchers.IO) {
        val out = mutableListOf<Change>()
        for (page in 1..2) {
            val arr = json.parseToJsonElement(get("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases?per_page=100&page=$page",
                "application/vnd.github+json")).jsonArray
            arr.forEach { e ->
                val o = e.jsonObject
                val tag = o["tag_name"]?.jsonPrimitive?.content ?: return@forEach
                if (!tag.startsWith("v")) return@forEach   // server-latest etc. are not app versions
                val date = o["published_at"]?.jsonPrimitive?.content?.take(10)?.replace('-', '/') ?: ""
                out += Change(tag.removePrefix("v"), date, (o["body"]?.jsonPrimitive?.contentOrNull ?: "").trim())
            }
            if (arr.size < 100) break
        }
        out
    }

    /** Commit (first 7 chars) of the newest server image that finished building on GitHub. */
    suspend fun latestServer(): ServerBuild? = withContext(Dispatchers.IO) {
        // the note the server build leaves at a download address (no hourly limit)
        try {
            val o = json.parseToJsonElement(get("https://github.com/${BuildConfig.UPDATE_REPO}/releases/download/server-latest/server.json")).jsonObject
            val at = o["at"]?.jsonPrimitive?.content?.let { java.time.Instant.parse(it).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime() }
            return@withContext ServerBuild(o["sha"]!!.jsonPrimitive.content, o["number"]?.jsonPrimitive?.content?.toIntOrNull(), at)
        } catch (_: Exception) { /* not published yet: ask the API */ }
        try {
            val body = get("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/actions/workflows/server-image.yml/runs?branch=main&status=success&per_page=1",
                "application/vnd.github+json")
            val run = json.parseToJsonElement(body).jsonObject["workflow_runs"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@withContext null
            val at = run["run_started_at"]?.jsonPrimitive?.content?.let {
                java.time.Instant.parse(it).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime() }
            ServerBuild(run["head_sha"]!!.jsonPrimitive.content.take(7), run["run_number"]?.jsonPrimitive?.content?.toIntOrNull(), at)
        } catch (e: Exception) { null }
    }

    /** A server version: "2026-11-22-2244-39-1a7a067" (newer) or "2026-11-22-1a7a067" (older). */
    data class ServerBuild(val sha: String, val number: Int?, val at: java.time.LocalDateTime?) {
        fun label(): String {
            val time = at?.let { "${it.monthValue}月${it.dayOfMonth}日 %d:%02d".format(it.hour, it.minute) }
            return listOfNotNull(number?.let { "第${it}版" }, time).joinToString("・").ifEmpty { "番号のない版" }
        }
        companion object {
            fun parse(s: String): ServerBuild? {
                val p = s.split('-')
                if (p.size < 4) return null
                val date = runCatching { java.time.LocalDate.of(p[0].toInt(), p[1].toInt(), p[2].toInt()) }.getOrNull() ?: return null
                return if (p.size >= 6) {
                    val hm = p[3].padStart(4, '0')
                    ServerBuild(p.last(), p[4].toIntOrNull(), date.atTime(hm.take(2).toInt(), hm.takeLast(2).toInt()))
                } else ServerBuild(p.last(), null, date.atStartOfDay())
            }
        }
    }

    /** Through the Synology: for a phone that cannot reach GitHub (its VPN lets only PhotoHub through, and
     *  that way has no internet). The file is checked the same way (hash, signing key). */
    private suspend fun fetchLatestViaNas(): AppRelease? {
        val base = app.net.baseUrl() ?: return null
        val body = app.net.client(app.prefs.current().token).newBuilder().callTimeout(30, TimeUnit.SECONDS).build()
            .newCall(Request.Builder().url("$base/api/app/latest").build()).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("Synology経由 HTTP ${r.code}")
                r.body!!.string()
            }
        val r = json.decodeFromString<AppRelease>(body)
        if (r.versionCode <= 0 || r.apk.isBlank()) return null
        return r.copy(apkUrl = "$base/api/app/apk/${r.apk}")
    }

    private suspend fun fetchLatestAny(): AppRelease? = try { fetchLatest() } catch (e: Exception) {
        // GitHub did not answer (time-out ...): ask the Synology to fetch it
        try { fetchLatestViaNas() ?: throw e } catch (e2: Exception) { throw IllegalStateException("GitHubにもSynologyにもつながりません（${e.message} / ${e2.message}）") }
    }

    private fun fetchLatest(): AppRelease? {
        // the fixed-name manifest of the newest release, from the download address (no hourly limit)
        try {
            val r = json.decodeFromString<AppRelease>(get("https://github.com/${BuildConfig.UPDATE_REPO}/releases/latest/download/PhotoHub.json"))
            if (r.versionCode > 0 && r.apk.isNotBlank())
                return r.copy(apkUrl = "https://github.com/${BuildConfig.UPDATE_REPO}/releases/download/v${r.versionName}/${r.apk}")
        } catch (e: java.io.IOException) { throw e   // GitHub not reachable: no point asking its API (the Synology is next)
        } catch (_: Exception) { /* releases before this file existed: ask the API */ }
        val body = try {
            get("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest", "application/vnd.github+json")
        } catch (e: IllegalStateException) {
            if (e.message == "HTTP 404") return null  // no release published yet
            throw e
        }
        val rel = json.decodeFromString<GhRelease>(body)
        if (rel.draft || rel.prerelease) return null
        val manifest = rel.assets.firstOrNull { it.name.startsWith("photohub-") && it.name.endsWith(".json") } ?: return null
        val r = json.decodeFromString<AppRelease>(get(manifest.url))
        val apk = rel.assets.firstOrNull { it.name == r.apk } ?: return null
        return r.copy(apkUrl = apk.url, size = if (r.size > 0) r.size else apk.size)
    }

    suspend fun check(): AppRelease? = withContext(Dispatchers.IO) {
        _state.value = State.Checking
        try {
            val r = fetchLatestAny() ?: run { _state.value = State.UpToDate; return@withContext null }
            if (r.versionCode > currentVersionCode) {
                // a file downloaded earlier and still valid?
                val f = apkFile(r)
                _state.value = if (f.exists() && sha256(f) == r.sha256) State.Ready(r, f) else State.Available(r)
                r
            } else {
                _state.value = State.UpToDate
                null
            }
        } catch (e: Exception) {
            _state.value = State.Failed("確認できません: ${e.message}")
            null
        }
    }

    private fun apkFile(r: AppRelease) = File(File(app.cacheDir, "updates").apply { mkdirs() }, "photohub-${r.versionCode}.apk")

    suspend fun download(r: AppRelease): File? = withContext(Dispatchers.IO) {
        try {
            val out = apkFile(r)
            File(out.parentFile, "").listFiles()?.filter { it != out }?.forEach { it.delete() }  // old downloads
            val tmp = File(out.path + ".part")
            // from the Synology (see fetchLatestViaNas): with this phone's login; from GitHub: the plain client
            val client = if (r.apkUrl.contains("/api/app/apk/"))
                app.net.client(app.prefs.current().token).newBuilder().readTimeout(10, TimeUnit.MINUTES).build() else http
            val t0 = System.currentTimeMillis()
            client.newCall(Request.Builder().url(r.apkUrl).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val body = resp.body!!
                    val total = body.contentLength().takeIf { it > 0 } ?: r.size
                    var done = 0L
                    tmp.outputStream().use { o ->
                        body.byteStream().use { i ->
                            val buf = ByteArray(1 shl 16)
                            while (true) {
                                val n = i.read(buf)
                                if (n < 0) break
                                o.write(buf, 0, n)
                                done += n
                                _state.value = State.Downloading(r, if (total > 0) (done * 100 / total).toInt() else 0)
                            }
                        }
                    }
                }
            AppLog.time(if (r.apkUrl.contains("/api/app/apk/")) "アプリのダウンロード（Synology経由）" else "アプリのダウンロード（GitHub）",
                System.currentTimeMillis() - t0)
            verify(tmp, r)?.let { tmp.delete(); throw IllegalStateException(it) }
            tmp.renameTo(out)
            _state.value = State.Ready(r, out)
            out
        } catch (e: Exception) {
            _state.value = State.Failed("ダウンロードできません: ${e.message}")
            null
        }
    }

    /** null = OK, else the reason the file must not be installed. */
    fun verify(file: File, r: AppRelease): String? {
        if (r.sha256.isBlank() || sha256(file) != r.sha256.lowercase()) return "ファイルが壊れています（ハッシュ不一致）"
        val pm = app.packageManager
        val info = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: return "APKとして読めません"
        if (info.packageName != app.packageName) return "別のアプリのAPKです"
        if (info.longVersionCode <= currentVersionCode) return "新しい版ではありません"
        val mine = signers(pkgInfo(app.packageName))
        val theirs = signers(info)
        if (mine.isEmpty() || mine != theirs) return "署名がインストール済みのアプリと違います（同じ鍵でビルドしてください）"
        return null
    }

    private fun signers(info: PackageInfo?): Set<String> {
        val si = info?.signingInfo ?: return emptySet()
        val sigs = if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        return sigs.orEmpty().map { sha256(it.toByteArray()) }.toSet()
    }

    /** Hands the APK to Android's installer. Updates of ourselves can be silent on Android 12+. */
    fun install(file: File) {
        _state.value = State.Installing
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("photohub.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val pi = PendingIntent.getBroadcast(app, id, Intent(app, InstallResultReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            session.commit(pi.intentSender)
        }
    }

    fun onInstallFailed(message: String) { _state.value = State.Failed(message) }

    /**
     * One tap (or none, in the background): download if needed and install. Android asks once more only
     * when PhotoHub is not yet the app that installed itself (e.g. right after an install from the
     * browser); from then on it updates itself without asking. Returns false when the permission to
     * install apps is missing (the caller opens that setting).
     */
    suspend fun updateNow(): Boolean {
        val r = when (val x = state.value) {
            is State.Ready -> { if (!canInstall()) return false; install(x.file); return true }
            is State.Available -> x.release
            else -> check() ?: return true
        }
        val f = (state.value as? State.Ready)?.file ?: download(r) ?: return true
        if (!canInstall()) return false
        install(f)
        return true
    }

    /** After the app went to the background with a new version waiting: install it then (not while in use). */
    fun installWhenAway(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniqueWork("photohub-update-away", androidx.work.ExistingWorkPolicy.REPLACE,
            androidx.work.OneTimeWorkRequestBuilder<UpdateWorker>().setInitialDelay(1, TimeUnit.MINUTES).build())
    }

    companion object {
        const val CHANNEL = "updates"
        const val NOTIFY_ID = 4201

        fun sha256(f: File): String = f.inputStream().use { LocalIndexer.sha256(it) }
        fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "アプリの更新", NotificationManager.IMPORTANCE_DEFAULT))
        }

        fun notify(ctx: Context, title: String, text: String, intent: Intent, id: Int = NOTIFY_ID) {
            ensureChannel(ctx)
            val pi = PendingIntent.getActivity(ctx, 0, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_update).setContentTitle(title).setContentText(text)
                .setContentIntent(pi).setAutoCancel(true).build()
            try { ctx.getSystemService(NotificationManager::class.java).notify(id, n) } catch (_: SecurityException) {}
        }

        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<UpdateWorker>(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("photohub-update", ExistingPeriodicWorkPolicy.UPDATE, req)
        }
    }
}

/** Background: check twice a day on Wi-Fi; download and install new versions automatically. */
class UpdateWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as PhotoHubApp
        if (!app.prefs.current().autoUpdate) return Result.success()
        if (app.net.isMetered()) return Result.success()   // Wi-Fi only (checked past the VPN)
        val u = app.updater
        val r = u.check() ?: return Result.success()
        val file = (u.state.value as? Updater.State.Ready)?.file ?: u.download(r) ?: return Result.retry()
        if (u.canInstall()) {
            u.install(file)
        } else {
            Updater.notify(app, "PhotoHub ${r.versionName} があります", "タップして更新してください",
                Intent(app, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_UPDATE, true))
        }
        return Result.success()
    }
}

/** Result of PackageInstaller. When Android needs the person to confirm, ask them. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext as PhotoHubApp
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                // shown directly when the app is open; otherwise via a notification
                try { ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                Updater.notify(ctx, "PhotoHubを更新します", "タップしてインストールを確認してください", confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> Unit  // the app restarts on the new version
            else -> app.updater.onInstallFailed(
                "インストールできません: " + (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "不明"))
        }
    }
}


/** The app was replaced by a new version (it does not restart by itself): say so, a tap opens it. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val v = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Exception) { "" }
        Updater.notify(ctx, "PhotoHub を $v に更新しました", "タップして開く（変更点が出ます）",
            Intent(ctx, MainActivity::class.java))
    }
}
