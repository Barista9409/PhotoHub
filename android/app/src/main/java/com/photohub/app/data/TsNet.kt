package com.photohub.app.data

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Tailscale inside PhotoHub (tsnet, Tailscale's library for embedding it in a program; built from
 * android/tsnet into tsbridge.aar). Away from home the app reaches the Synology through it, so the
 * phone needs neither the Tailscale app nor a VPN, and no other app is affected.
 *
 * The phone joins the person's tailnet as a device of its own (logged in once in a browser); the
 * app talks to 127.0.0.1:<port>, which is passed on to the Synology's Tailscale address.
 */
class TsNet(private val ctx: Context) {
    private val sp = ctx.getSharedPreferences("tsnet", Context.MODE_PRIVATE)
    @Volatile private var started = false
    @Volatile private var broken: String? = null

    /** Off until the person turns it on (v0.55.1 ended the app at start on a phone: never again unasked). */
    var enabled: Boolean
        get() = sp.getBoolean("on2", false)
        set(v) {
            sp.edit().putBoolean("on2", v).putBoolean("crashed", false).apply()
            if (!v) { stop(); sp.edit().putBoolean("inflight", false).apply() }
        }

    /** The app ended while it was starting last time: it was turned off by itself. */
    val crashed: Boolean get() = sp.getBoolean("crashed", false)

    /** Once per app start: a crash report Tailscale left (the app ended inside it) goes to the error record. */
    fun reportCrash() {
        val f = ctx.filesDir.resolve("tsnet/crash.txt")
        val text = try { if (f.exists()) f.readText() else "" } catch (_: Exception) { "" }
        if (text.isNotBlank()) AppLog.error("内蔵Tailscaleでアプリが止まった", RuntimeException(text.take(6000)))
        try { f.delete() } catch (_: Exception) {}
        // started last time and the app did not live a minute after. Being swiped away, updated or cleared from
        // memory is not a crash: Android knows why it ended. Only a crash turns it off until turned on again.
        if (sp.getBoolean("inflight", false)) {
            val exit = lastExit(sp.getInt("pid", 0))
            if (text.isBlank() && exit != null && !isCrash(exit.reason, exit.status)) {
                sp.edit().putBoolean("inflight", false).commit()
                return
            }
            sp.edit().putBoolean("inflight", false).putBoolean("on2", false).putBoolean("crashed", true).commit()
            if (text.isBlank()) AppLog.error("内蔵Tailscaleでアプリが止まった（記録なし）",
                msg = exit?.let { "reason=${it.reason} status=${it.status} ${it.description ?: ""}" } ?: "終わった理由は不明")
        }
    }

    /** How Android says that process ended; null when it does not know (before Android 11, or no record). */
    private fun lastExit(pid: Int): ApplicationExitInfo? {
        if (Build.VERSION.SDK_INT < 30 || pid == 0) return null
        return try {
            ctx.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(ctx.packageName, pid, 1).firstOrNull()
        } catch (_: Exception) { null }
    }

    /** Starts it when it is on (returns at once; it comes up in the background). */
    suspend fun ensureStarted(user: String = "") = withContext(Dispatchers.IO) {
        if (!enabled || started || broken != null) return@withContext
        try {
            val dir = ctx.filesDir.resolve("tsnet").apply { mkdirs() }
            val who = user.ifBlank { sp.getString("user", "") ?: "" }
            if (user.isNotBlank()) sp.edit().putString("user", user).apply()
            val name = listOf("photohub", who, Build.MODEL).filter { it.isNotBlank() }.joinToString("-")
                .lowercase().replace(Regex("[^a-z0-9-]+"), "-").trim('-').take(60)
            sp.edit().putBoolean("inflight", true).putInt("pid", android.os.Process.myPid()).commit()
            // Go reads these once, when the library loads: places an app can write to
            try {
                android.system.Os.setenv("HOME", dir.absolutePath, true)
                android.system.Os.setenv("TMPDIR", ctx.cacheDir.absolutePath, true)
            } catch (_: Exception) {}
            com.photohub.ts.tsbridge.Tsbridge.start(dir.absolutePath, name)
            started = true
            // still alive a minute later: it did not end the app
            Thread { Thread.sleep(60_000); sp.edit().putBoolean("inflight", false).apply() }.apply { isDaemon = true }.start()
        } catch (e: Throwable) {   // UnsatisfiedLinkError on a phone the library is not built for, too
            sp.edit().putBoolean("inflight", false).apply()
            broken = e.message ?: e.javaClass.simpleName
            AppLog.error("内蔵Tailscaleの起動", e)
        }
    }

    fun stop() {
        if (!started) return
        try { com.photohub.ts.tsbridge.Tsbridge.stop() } catch (_: Throwable) {}
        started = false
    }

    /** "Running", "NeedsLogin", "Starting", "NoState", "Stopped" or "Off". */
    fun state(): String = when {
        !enabled -> "Off"
        broken != null -> "Broken"
        !started -> "Stopped"
        else -> try { com.photohub.ts.tsbridge.Tsbridge.state() } catch (_: Throwable) { "NoState" }
    }

    fun authUrl(): String = if (started) try { com.photohub.ts.tsbridge.Tsbridge.authURL() } catch (_: Throwable) { "" } else ""
    fun self(): String = if (started) try { com.photohub.ts.tsbridge.Tsbridge.self() } catch (_: Throwable) { "" } else ""
    fun lastError(): String = broken ?: if (started) try { com.photohub.ts.tsbridge.Tsbridge.lastError() } catch (_: Throwable) { "" } else ""
    fun logs(): String = if (started) try { com.photohub.ts.tsbridge.Tsbridge.logs() } catch (_: Throwable) { "" } else ""

    /** Signs this phone out (it is asked to log in again the next time). */
    suspend fun logout() = withContext(Dispatchers.IO) {
        try { com.photohub.ts.tsbridge.Tsbridge.logout() } catch (e: Throwable) { AppLog.error("内蔵Tailscaleのログアウト", e) }
    }

    /**
     * The address to reach the Synology through it ("http://127.0.0.1:<port>"), or null while it is not
     * logged in / not through yet. [remoteUrl]: the Synology's Tailscale address (http://100.x.y.z:8765).
     */
    fun localBase(remoteUrl: String): String? {
        if (!started || remoteUrl.isBlank()) return null
        val u = try { java.net.URI(remoteUrl) } catch (_: Exception) { return null }
        val host = u.host ?: return null
        val port = if (u.port > 0) u.port else 8765
        return try {
            if (com.photohub.ts.tsbridge.Tsbridge.state() != "Running") return null
            "http://127.0.0.1:" + com.photohub.ts.tsbridge.Tsbridge.forward("$host:$port")
        } catch (_: Throwable) { null }
    }

    companion object {
        /** Did the app end by itself failing (as opposed to being closed, updated or cleared from memory)?
         *  Unknown reasons count as a failure: turning it off is the safe side. */
        fun isCrash(reason: Int, status: Int): Boolean = when (reason) {
            ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED,
            ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_PERMISSION_CHANGE,
            ApplicationExitInfo.REASON_DEPENDENCY_DIED, ApplicationExitInfo.REASON_FREEZER,
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE, ApplicationExitInfo.REASON_PACKAGE_UPDATED,
            ApplicationExitInfo.REASON_OTHER -> false
            ApplicationExitInfo.REASON_SIGNALED -> status != 9   // SIGKILL: the system took it away
            else -> true
        }
    }
}
