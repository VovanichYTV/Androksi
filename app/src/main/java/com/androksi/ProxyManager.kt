package com.androksi

import android.content.Context
import com.androksi.core.CfDomainStore
import com.androksi.core.LogEntry
import com.androksi.core.ProxyConfig
import com.androksi.core.ProxyCore
import com.androksi.core.ProxyLog
import com.androksi.core.ProxyStats
import com.androksi.core.generateSecretHex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.androksi.core.PathCheck
import java.util.concurrent.TimeUnit
import android.os.SystemClock

/**
 * Singleton that owns the proxy core and exposes its state to the UI.
 * The foreground service only controls the lifecycle.
 */
object ProxyManager {

    data class UiState(
        val running: Boolean = false,
        val port: Int = 1443,
        val secretHex: String = "",
        val activeConnections: Int = 0,
        val summary: String = "",
        val up: Long = 0,
        val down: Long = 0,
        val upRate: Long = 0,
        val downRate: Long = 0,
        val responding: Int = 0,
        val media: Int = 0,
        val route: String = "",
        val checking: Boolean = false,
        val checked: Boolean = false,
        val chatCheck: PathCheck? = null,
        val mediaCheck: PathCheck? = null,
        val online: Boolean = true,
        val busy: Boolean = false,
        /** Human-readable start failure (port busy, etc.); null when ok. */
        val lastError: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    val log = ProxyLog()

    @Volatile
    var core: ProxyCore? = null
        private set

    @Volatile var visible = false
    private var statsTimer: java.util.concurrent.ScheduledFuture<*>? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun isRunning(): Boolean = core?.running == true

    /**
     * The secret as the client must use it: the ee secret (secret + masking
     * domain) when Fake TLS is on, the plain dd secret otherwise.
     */
    private fun clientSecretHex(prefs: Prefs): String {
        val secret = prefs.secretHex ?: ""
        if (secret.isEmpty()) return ""
        val ftls = prefs.fakeTlsDomain.trim()
        return if (ftls.isNotEmpty()) com.androksi.core.FakeTls.eeSecret(secret, ftls) else "dd$secret"
    }

    /**
     * Single background worker for all start/stop operations.
     *
     * ANR fix: start()/stop() must NEVER run on the main thread — stopping the
     * core closes sockets and the WS pool, which can take a long time on bad
     * networks. The service and the activity route everything through here.
     */
    private val worker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "androksi-worker").apply { isDaemon = true }
    }

    /** Start asynchronously; [onDone] is invoked on the worker thread. */
    fun startAsync(context: Context, onDone: ((success: Boolean) -> Unit)? = null) {
        _state.update { it.copy(busy = true) }
        worker.execute {
            val ok = try {
                start(context)
                true
            } catch (e: Exception) {
                false
            }
            _state.update { it.copy(busy = false) }
            onDone?.invoke(ok)
        }
    }

    /** Stop asynchronously; [onDone] is invoked on the worker thread. */
    fun stopAsync(context: Context, onDone: (() -> Unit)? = null) {
        _state.update { it.copy(busy = true) }
        worker.execute {
            try {
                stop(context)
            } finally {
                _state.update { it.copy(busy = false) }
                onDone?.invoke()
            }
        }
    }

    internal fun configuration(prefs: Prefs, secret: String): ProxyConfig {
        val userDomains = prefs.cfUserDomains.split(',', ' ', ';')
            .map { it.trim() }.filter { it.isNotEmpty() }
        val workerDomains = prefs.cfWorkerDomains.split(',', ' ', ';')
            .map { it.trim() }.filter { it.isNotEmpty() }

        return ProxyConfig(
            host = "127.0.0.1",
            port = prefs.port,
            secretHex = secret,
            cfEnabled = prefs.cfEnabled,
            cfUserDomains = userDomains,
            cfWorkerDomains = workerDomains,
            verbose = prefs.verbose,
            bufferKb = prefs.bufferKb,
            wsPoolSize = prefs.wsPoolSize,
            allowCfFallback80 = prefs.allowCfFallback80,
            maxLogMb = prefs.maxLogMb,
            fakeTlsDomain = prefs.fakeTlsDomain,
        )
    }

    /** Start (or restart) the proxy with the current settings. */
    @Synchronized
    fun start(context: Context) {
        stopCoreLocked()
        val app = context.applicationContext
        val prefs = Prefs(app)

        var secret = prefs.secretHex
        if (secret == null || !secret.matches(Regex("[0-9a-fA-F]{32}"))) {
            secret = generateSecretHex()
            prefs.secretHex = secret
        }

        val config = configuration(prefs, secret)
        log.maxBytes = prefs.maxLogMb.toLong() * 1024 * 1024

        val newCore = ProxyCore(
            config,
            log = log,
            stats = ProxyStats(),
            cfStore = CfDomainStore(log),
            onCfDomainsUpdated = { merged -> prefs.cfDomainsCache = merged.joinToString("\n") },
        )
        prefs.cfDomainsCache?.split('\n')
            ?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.let { newCore.cfStore.loadCached(it) }

        try {
            newCore.start() // throws if the port is busy
        } catch (e: Exception) {
            newCore.shutdown()
            _state.value = _state.value.copy(
                running = false,
                port = prefs.port,
                secretHex = clientSecretHex(prefs),
                lastError = friendlyStartError(app, e, prefs.port),
            )
            throw e
        }
        core = newCore
        prefs.wasRunning = true

        _state.value = UiState(running = true, port = prefs.port, secretHex = clientSecretHex(prefs), checking = true)
        val online = app.getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork != null
        if (!online) {
            newCore.networkChanged(false)
            _state.update { it.copy(online = false, checking = false) }
        }
        startStatsTimer(app)
    }

    private fun friendlyStartError(app: Context, e: Exception, port: Int): String =
        if (e is java.net.BindException || e.message?.contains("EADDRINUSE") == true) {
            app.getString(R.string.err_port_busy, port)
        } else {
            app.getString(R.string.err_start_failed, e.message)
        }

    fun networkChanged(online: Boolean) {
        worker.execute {
            core?.let { c ->
                c.networkChanged(online)
                _state.update { it.copy(online = online, checking = online, checked = false,
                    chatCheck = null, mediaCheck = null, responding = 0, media = 0, route = "") }
            }
        }
    }

    fun recheck() {
        worker.execute {
            core?.let {
                it.checkRoutes()
                _state.update { state -> state.copy(checking = it.checking, checked = false,
                    chatCheck = null, mediaCheck = null) }
            }
        }
    }

    /** Refresh port/secret shown on the home screen from the persisted settings. */
    fun syncFromPrefs(context: Context) {
        val prefs = Prefs(context.applicationContext)
        _state.update { it.copy(port = prefs.port, secretHex = clientSecretHex(prefs)) }
    }

    /** Stop the proxy and forget that it should auto-start. */
    @Synchronized
    fun stop(context: Context) {
        stopCoreLocked()
        Prefs(context.applicationContext).wasRunning = false
    }

    @Synchronized
    private fun stopCoreLocked() {
        statsTimer?.cancel(false)
        statsTimer = null
        releaseWakeLock()
        lastByteTotal = 0L
        lastActivityMs = 0L
        core?.shutdown()
        core = null
        _state.update { UiState(port = it.port, secretHex = it.secretHex, busy = it.busy) }
    }

    // ------------------------------------------------------------- wake lock

    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wakeExpiry = 0L
    private var lastByteTotal = 0L
    private var lastActivityMs = 0L

    /** Renew a bounded lock during traffic only. A stalled worker cannot keep the CPU awake. */
    private fun updateWakeLock(app: Context, hold: Boolean) {
        if (!hold) {
            releaseWakeLock()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now + 10_000L < wakeExpiry) return
        try {
            val lock = wakeLock ?: app.getSystemService(android.os.PowerManager::class.java)!!
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "androksi:proxy")
                .apply { setReferenceCounted(false) }
            lock.acquire(45_000L)
            wakeLock = lock
            wakeExpiry = now + 45_000L
        } catch (_: Exception) {
            log.d("Не удалось включить защиту от сна")
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
        wakeExpiry = 0L
    }

    private fun startStatsTimer(app: Context) {
        val c = core ?: return
        var prevUp = 0L
        var prevDown = 0L
        var last = SystemClock.elapsedRealtime()
        fun tick() {
            if (core !== c || !c.running) return
            val stats = c.stats
            val up = stats.bytesUp.get()
            val down = stats.bytesDown.get()
            val now = SystemClock.elapsedRealtime()
            val elapsed = (now - last).coerceAtLeast(1)
            if (up + down != lastByteTotal) {
                lastByteTotal = up + down
                lastActivityMs = now
            }
            val active = stats.connectionsActive.get().toInt()
            _state.update { it.copy(
                activeConnections = active, summary = "↓ " + ProxyStats.humanBytes(down) + "   ↑ " + ProxyStats.humanBytes(up),
                up = up, down = down,
                upRate = (up - prevUp) * 1000 / elapsed,
                downRate = (down - prevDown) * 1000 / elapsed,
                responding = stats.responding.get().toInt(), media = stats.respondingMedia.get().toInt(),
                route = stats.lastRoute, checking = c.checking, checked = c.checked,
                chatCheck = c.chatCheck, mediaCheck = c.mediaCheck,
            ) }
            last = now
            prevUp = up
            prevDown = down
            updateWakeLock(app, active > 0 && lastActivityMs != 0L && now - lastActivityMs < 15000)
            statsTimer = worker.schedule({ tick() }, if (visible || c.checking) 1000L else 5000L, TimeUnit.MILLISECONDS)
        }
        statsTimer = worker.schedule({ tick() }, 500L, TimeUnit.MILLISECONDS)
    }

    fun wireLogListener() {
        _logs.value = log.snapshot().takeLast(160)
        log.listener = { entry ->
            _logs.update { (it.takeLast(159) + entry) }
        }
    }

    fun clearLogs() {
        log.clear()
        _logs.value = emptyList()
    }

    fun proxyLink(context: Context): String {
        val prefs = Prefs(context.applicationContext)
        val secret = prefs.secretHex ?: ""
        val ftls = prefs.fakeTlsDomain.trim()
        val ee = if (ftls.isNotEmpty()) com.androksi.core.FakeTls.eeSecret(secret, ftls) else "dd$secret"
        return "tg://proxy?server=127.0.0.1&port=${prefs.port}&secret=$ee"
    }

    fun refreshCfDomains(context: Context, onDone: (Boolean) -> Unit) {
        val prefs = Prefs(context.applicationContext)
        val store = core?.cfStore ?: CfDomainStore(log)
        Thread {
            val ok = runCatching {
                store.refreshRemote { prefs.cfDomainsCache = it.joinToString("\n") }
            }.getOrDefault(false)
            main.post { onDone(ok) }
        }.apply { isDaemon = true; start() }
    }

    /** Regenerate the proxy secret and return it. */
    fun regenerateSecret(context: Context): String {
        val prefs = Prefs(context.applicationContext)
        val secret = generateSecretHex()
        prefs.secretHex = secret
        return secret
    }
}