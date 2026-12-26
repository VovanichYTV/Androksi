package com.androksi

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/** Persisted user settings. */
class Prefs(context: Context) {
    private val app = context.applicationContext

    private fun bootCount(): Int = runCatching {
        android.provider.Settings.Global.getInt(app.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    /** Only resume a session interrupted in this boot, on opening the UI. */
    fun shouldResume(): Boolean {
        if (!wasRunning) return false
        val now = bootCount()
        return now >= 0 && now == sp.getInt(KEY_STARTED_BOOT, -1)
    }


    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("androksi", Context.MODE_PRIVATE)

    var port: Int
        get() = sp.getInt(KEY_PORT, 1443)
        set(value) = sp.edit { putInt(KEY_PORT, value.coerceIn(1, 65535)) }

    var secretHex: String?
        get() = sp.getString(KEY_SECRET, null)
        set(value) = sp.edit { putString(KEY_SECRET, value) }

    var cfEnabled: Boolean
        get() = sp.getBoolean(KEY_CF_ENABLED, true)
        set(value) = sp.edit { putBoolean(KEY_CF_ENABLED, value) }

    /** Comma/space-separated list of user Cloudflare domains. */
    var cfUserDomains: String
        get() = sp.getString(KEY_CF_DOMAINS, "") ?: ""
        set(value) = sp.edit { putString(KEY_CF_DOMAINS, value) }

    /** Comma/space-separated list of user Cloudflare Worker domains. */
    var cfWorkerDomains: String
        get() = sp.getString(KEY_CF_WORKER_DOMAINS, "") ?: ""
        set(value) = sp.edit { putString(KEY_CF_WORKER_DOMAINS, value) }

    var verbose: Boolean
        get() = sp.getBoolean(KEY_VERBOSE, false)
        set(value) = sp.edit { putBoolean(KEY_VERBOSE, value) }

    var autoStart: Boolean
        get() = sp.getBoolean(KEY_AUTO_START, false)
        set(value) = sp.edit { putBoolean(KEY_AUTO_START, value) }

    var wasRunning: Boolean
        get() = sp.getBoolean(KEY_WAS_RUNNING, false)
        set(value) = sp.edit {
            putBoolean(KEY_WAS_RUNNING, value)
            if (value) putInt(KEY_STARTED_BOOT, bootCount()) else remove(KEY_STARTED_BOOT)
        }

    var cfDomainsCache: String?
        get() = sp.getString(KEY_CF_CACHE, null)
        set(value) = sp.edit { putString(KEY_CF_CACHE, value) }

    /** UI theme: 0 = follow system (auto), 1 = light, 2 = dark. */
    var theme: Int
        get() = sp.getInt(KEY_THEME, 0)
        set(value) = sp.edit { putInt(KEY_THEME, value.coerceIn(0, 2)) }

    // ---- Performance (mirrors Flowseal "Logs & performance") ----

    /** Opt into CF WebSocket port 80 only after the normal routes have failed. */
    var allowCfFallback80: Boolean
        get() = sp.getBoolean(KEY_ALLOW_CF_FALLBACK_80, false)
        set(value) = sp.edit { putBoolean(KEY_ALLOW_CF_FALLBACK_80, value) }

    /** Bridge read chunk size in KiB. */
    var bufferKb: Int
        get() = sp.getInt(KEY_BUFFER_KB, 64).coerceIn(16, 128)
        set(value) = sp.edit { putInt(KEY_BUFFER_KB, value.coerceIn(16, 128)) }

    /** Max idle WebSocket connections per (DC, media) pool slot. */
    var wsPoolSize: Int
        get() = sp.getInt(KEY_WS_POOL, 2).coerceIn(0, 4)
        set(value) = sp.edit { putInt(KEY_WS_POOL, value.coerceIn(0, 4)) }

    /** Max in-memory log size in MiB. */
    var maxLogMb: Int
        get() = sp.getInt(KEY_MAX_LOG_MB, 5)
        set(value) = sp.edit { putInt(KEY_MAX_LOG_MB, value.coerceIn(1, 50)) }

    /** Optional local ee mode for compatible clients. */
    var fakeTlsDomain: String
        get() = sp.getString(KEY_FAKE_TLS_DOMAIN, "") ?: ""
        set(value) = sp.edit { putString(KEY_FAKE_TLS_DOMAIN, value.trim()) }

    companion object {
        private const val KEY_PORT = "port"
        private const val KEY_SECRET = "secret"
        private const val KEY_CF_ENABLED = "cf_enabled"
        private const val KEY_CF_DOMAINS = "cf_domains"
        private const val KEY_CF_WORKER_DOMAINS = "cf_worker_domains"
        private const val KEY_VERBOSE = "verbose"
        private const val KEY_AUTO_START = "auto_start"
        private const val KEY_STARTED_BOOT = "started_boot"
        private const val KEY_WAS_RUNNING = "was_running"
        private const val KEY_CF_CACHE = "cf_cache"
        private const val KEY_THEME = "theme"
        private const val KEY_ALLOW_CF_FALLBACK_80 = "allow_cf_fallback_80"
        private const val KEY_BUFFER_KB = "buffer_kb"
        private const val KEY_WS_POOL = "ws_pool"
        private const val KEY_MAX_LOG_MB = "max_log_mb"
        private const val KEY_FAKE_TLS_DOMAIN = "fake_tls_domain"
    }
}