package com.photohub.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import com.photohub.app.data.api.PhotoHubApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit

/**
 * Picks the NAS address: the LAN URL when it answers (at home), otherwise the Tailscale URL
 * (spec F6 "自宅ではLAN、外出先ではTailscale経由を自動で切り替える").
 */
class Net(private val ctx: Context, private val prefs: Prefs) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    /** Tailscale inside PhotoHub: away from home, no Tailscale app / VPN needed */
    val ts = TsNet(ctx)

    @Volatile private var cachedBase: String? = null
    @Volatile private var cachedAt = 0L

    init {
        // Wi-Fi <-> mobile: the address chosen a moment ago (home LAN or Tailscale) may be wrong now - choose
        // again at once instead of waiting up to 8 seconds per request on an address that cannot answer
        try {
            ctx.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) { cachedBase = null }
                override fun onLost(network: android.net.Network) { cachedBase = null }
                override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
                    val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    if (wifi != lastWifi) { lastWifi = wifi; cachedBase = null }
                }
            })
        } catch (_: Exception) {}
    }
    @Volatile private var lastWifi: Boolean? = null

    fun client(token: String): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val req = chain.request()
            val t0 = System.currentTimeMillis()
            // "/api/thumb/<hash>" -> "/api/thumb/…": one line per kind of request in the summary
            val path = req.url.encodedPath.replace(Regex("/[0-9a-zA-Z:_-]{20,}.*$"), "/…").replace(Regex("/[0-9]+(?=/|$)"), "/n")
            try {
                val r = chain.proceed(req.newBuilder().header("Authorization", "Bearer $token").build())
                val ms = System.currentTimeMillis() - t0
                if (r.code >= 500) AppLog.error("Synology $path: HTTP ${r.code}")
                if (ms > 3000 && !path.startsWith("/api/upload") && !path.startsWith("/api/original")) AppLog.time("遅い通信 $path", ms)
                r
            } catch (e: java.io.IOException) {
                // the app gave up on it itself (the screen was left, a newer request replaced it): not a failure
                if (!chain.call().isCanceled()) AppLog.error("Synology $path: つながらない", e)
                throw e
            }
        }
        .build()

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS).readTimeout(3, TimeUnit.SECONDS).build()

    /**
     * Whether the phone is really on mobile data. Looks past a VPN (Tailscale always on): Android
     * treats a VPN as metered, which would make "Wi-Fi only" work wait forever even on Wi-Fi.
     */
    @Suppress("DEPRECATION")
    fun isMetered(): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val real = cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }
            .filter { !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
        if (real.any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) }) return false
        if (real.any { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }) return true
        return cm.isActiveNetworkMetered
    }

    fun isOnline(): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    /** Wi-Fi SSID if readable (needs location permission); null otherwise. */
    @Suppress("DEPRECATION")
    fun currentSsid(): String? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val info = (caps.transportInfo as? WifiInfo) ?: ctx.applicationContext.getSystemService(WifiManager::class.java).connectionInfo
        val ssid = info?.ssid?.trim('"') ?: return null
        return ssid.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    }

    // through the built-in Tailscale the first request may wait for a relay / direct path: more time
    private val tsProbeClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build()

    /** Why the last search for the Synology found nothing (for the error record; no addresses). */
    @Volatile var lastFailure: String = ""
        private set

    private fun answers(base: String, why: ((String) -> Unit)? = null): Boolean = try {
        (if (base.startsWith("http://127.0.0.1:")) tsProbeClient else probeClient).newCall(Request.Builder().url("$base/api/health").build()).execute().use {
            if (!it.isSuccessful) why?.invoke("HTTP ${it.code}")
            it.isSuccessful
        }
    } catch (e: Exception) {
        why?.invoke(e.javaClass.simpleName)
        false
    }

    suspend fun baseUrl(force: Boolean = false): String? = withContext(Dispatchers.IO) {
        val s = prefs.current()
        val now = System.currentTimeMillis()
        cachedBase?.let { if (!force && now - cachedAt < 60_000) return@withContext it }
        // At home (SSID matches, or SSID unknown) try the LAN first; away, go straight to Tailscale.
        val ssid = currentSsid()
        val onWifi = try {
            ctx.getSystemService(ConnectivityManager::class.java).let { cm -> cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        } catch (_: Exception) { true }
        val away = !onWifi || s.homeSsid.isNotBlank() && ssid != null && ssid != s.homeSsid || (ssid == null && isMetered())
        ts.ensureStarted()
        // the built-in Tailscale first (no app / VPN needed), then the Tailscale app's VPN if it is on
        val viaTs = ts.localBase(s.remoteUrl) ?: ""
        val ordered = (if (away) listOf(viaTs, s.remoteUrl, s.lanUrl) else listOf(s.lanUrl, viaTs, s.remoteUrl))
            .filter { it.isNotBlank() }
        val tried = mutableListOf<String>()
        val found = ordered.firstOrNull { base ->
            val label = when (base) { viaTs -> "内蔵Tailscale"; s.lanUrl -> "自宅LAN"; else -> "Tailscaleのアプリ" }
            answers(base) { tried += "$label: $it" }
        }
        if (found == null) lastFailure = "回線=${if (onWifi) "Wi-Fi" else "Wi-Fi以外"} 判定=${if (away) "外出先" else "自宅"} " +
            "内蔵Tailscale=${ts.state()} ／ " + tried.joinToString("、").ifBlank { "試す接続先なし" }
        cachedBase = found
        cachedAt = now
        found
    }

    suspend fun api(force: Boolean = false): PhotoHubApi? {
        val base = baseUrl(force) ?: return null
        val token = prefs.current().token
        return Retrofit.Builder()
            .baseUrl("$base/")
            .client(client(token))
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(PhotoHubApi::class.java)
    }

    suspend fun isHomeLan(): Boolean {
        val s = prefs.current()
        if (s.homeSsid.isNotBlank()) return currentSsid() == s.homeSsid
        return s.lanUrl.isNotBlank() && withContext(Dispatchers.IO) { answers(s.lanUrl) }
    }
}
