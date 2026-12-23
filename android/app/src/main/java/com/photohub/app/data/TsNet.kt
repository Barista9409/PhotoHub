package com.photohub.app.data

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

    var enabled: Boolean
        get() = sp.getBoolean("on", true)
        set(v) {
            sp.edit().putBoolean("on", v).apply()
            if (!v) stop()
        }

    /** Starts it when it is on (cheap when it already runs). */
    suspend fun ensureStarted(user: String = "") = withContext(Dispatchers.IO) {
        if (!enabled || started || broken != null) return@withContext
        try {
            val dir = ctx.filesDir.resolve("tsnet").apply { mkdirs() }
            val who = user.ifBlank { sp.getString("user", "") ?: "" }
            if (user.isNotBlank()) sp.edit().putString("user", user).apply()
            val name = listOf("photohub", who, Build.MODEL).filter { it.isNotBlank() }.joinToString("-")
                .lowercase().replace(Regex("[^a-z0-9-]+"), "-").trim('-').take(60)
            com.photohub.ts.tsbridge.Tsbridge.start(dir.absolutePath, name)
            started = true
        } catch (e: Throwable) {   // UnsatisfiedLinkError on a phone the library is not built for, too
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
}
