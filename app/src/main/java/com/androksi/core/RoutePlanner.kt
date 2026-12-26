package com.androksi.core

import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal data class Target(val dc: Int, val media: Boolean, val test: Boolean = false) {
    val signed get() = if (media) -dc else dc
    val label get() = "DC$dc" + (if (media) " • медиа" else "") + (if (test) " • test" else "")
}

internal enum class Via(val title: String) {
    WEB("WebSocket"), WORKER("Worker"), CF("Cloudflare"), TCP("TCP")
}

internal data class Route(
    val via: Via, val host: String, val sni: String = host,
    val path: String = DcTable.WS_PATH, val secure: Boolean = true,
    val port: Int = if (secure) 443 else 80, val base: String? = null,
) {
    val plainRelay get() = via == Via.CF && !secure && base != null
    val title get() = if (plainRelay) "CF · 80" else via.title

    fun dial(socket: Socket = Socket(), timeoutMs: Int = 3200): Uplink {
        if (via != Via.TCP) {
            val ws = WsDialer.dial(host, port, sni, secure, path, timeoutMs, socket)
            return Uplink(ws, null)
        }
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            return Uplink(null, socket)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }
}

internal class Uplink(val ws: RawWebSocket?, private val tcp: Socket?) : Closeable {
    private val input = tcp?.getInputStream()
    private val output = tcp?.getOutputStream()
    fun read(buffer: ByteArray) = ws?.readChunk(buffer) ?: input!!.read(buffer)
    fun send(bytes: ByteArray) {
        if (ws != null) ws.send(bytes) else output!!.write(bytes)
    }
    fun writeTcp(bytes: ByteArray, n: Int) = output!!.write(bytes, 0, n)
    fun timeout(ms: Int) {
        ws?.timeout(ms)
        tcp?.soTimeout = ms
    }
    override fun close() {
        ws?.close()
        runCatching { tcp?.close() }
    }
}

data class PathCheck(val via: String, val ms: Long)

/**
 * Share one route discovery across concurrent connections to a DC. A probe
 * uses its own throwaway stream. The user's first packet only ever goes to
 * the winner. Cached routes are scoped to one Android network and DC type.
 */
internal class RoutePlanner(
    private val config: ProxyConfig,
    private val store: CfDomainStore,
    private val stats: ProxyStats,
    private val log: ProxyLog,
    private val overrideRoutes: ((Target) -> List<Route>)? = null,
) : Closeable {
    private val probes = ScheduledThreadPoolExecutor(12) {
        Thread(it, "androksi-route").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    // Slow DNS or TLS on one network must not queue every fallback behind
    // blocked dials. Only allocate these threads if the user opts in.
    private val fallbackProbes = ScheduledThreadPoolExecutor(4) {
        Thread(it, "androksi-relay").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        setKeepAliveTime(15, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    private val pending = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = ConcurrentHashMap<Target, Slot>()
    private data class Cooldown(val until: Long, val rateLimited: Boolean)
    private val cooling = ConcurrentHashMap<Pair<Target, Route>, Cooldown>()
    private val guard = DirectRouteGuard()
    @Volatile private var closed = false

    private class Slot {
        @Volatile var selected: Verified? = null
        @Volatile var checked: PathCheck? = null
        var completed = Long.MIN_VALUE
        var retryAt = 0L
    }

    private inner class Verified(val target: Target, val route: Route, val ms: Long) {
        val until = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
        val pool = if (route.via == Via.TCP || config.wsPoolSize <= 0) null
        else WsPool(log, config.wsPoolSize.coerceIn(1, 4)) { _, _, _, _ ->
            if (closed) null else dialTracked(route).ws
        }
        fun warm() = pool?.scheduleRefill("${target.dc}:${target.media}", target.dc, target.media)
        fun connect(init: ByteArray): Uplink {
            val ws = pool?.borrow(target.dc, target.media)
            if (ws != null) {
                try {
                    ws.send(init)
                    stats.poolHits.incrementAndGet()
                    return Uplink(ws, null)
                } catch (_: IOException) {
                    // A server can close an unused socket before its local TTL.
                    // Retry a fresh connection, never replay a client packet.
                    ws.close()
                    pool.drain(target.dc, target.media)
                }
            }
            stats.poolMisses.incrementAndGet()
            val up = dialTracked(route)
            try {
                up.send(init)
                return up
            } catch (e: Exception) {
                up.close()
                throw e
            }
        }
        fun stop() = pool?.closeAll()
    }

    private fun dialTracked(route: Route): Uplink {
        val socket = Socket()
        pending.add(socket)
        try {
            if (closed) throw IOException("Stopped")
            val up = route.dial(socket)
            if (closed) {
                up.close()
                throw IOException("Stopped")
            }
            return up
        } finally {
            pending.remove(socket)
            if (closed) runCatching { socket.close() }
        }
    }

    internal fun candidates(t: Target, refresh: Boolean): List<Route> {
        val list = overrideRoutes?.invoke(t) ?: buildList {
            val domains = DcTable.wsDomains(t.dc, t.media)
            val front = config.dcFrontendOverrides[t.dc] ?: DcTable.KWS_FRONTEND_IPS[t.dc]
            val path = if (t.test) DcTable.WS_PATH_TEST else DcTable.WS_PATH
            val dst = (if (t.test) DcTable.DC_TEST_IPS else DcTable.DC_DEFAULT_IPS)[t.dc]
            val paused = !refresh && guard.isBlocked(t.dc, t.media)
            if (!paused && front != null) add(Route(Via.WEB, front, domains.first(), path))
            if (!t.test && dst != null) {
                config.cfWorkerDomains.filter(store::isValidDomain).distinct().take(2).forEach {
                    add(Route(Via.WORKER, it, path = ProxyCore.workerPath(t.dc, dst)))
                }
            }
            if (!t.test && config.cfEnabled) {
                val bases = store.orderedForDial().take(3)
                for (base in bases) {
                    add(Route(Via.CF, "kws${t.dc}.$base", base = base))
                }
            }
            if (dst != null) add(Route(Via.TCP, dst))
            // The DNS route may have an independent IPv6 path, even if the
            // hardcoded IPv4 frontend is temporarily unavailable.
            for (name in domains) add(Route(Via.WEB, name, name, path))
            // Telegram's additional MTProto ports can be available even when
            // the operator's 443 path fails. They never carry TLS credentials.
            if (dst != null) {
                add(Route(Via.TCP, dst, port = 5222))
                add(Route(Via.TCP, dst, port = 80))
            }
            // Only try the alternate HTTPS port for Cloudflare endpoints.
            // TLS and hostname checks are identical on both ports.
            if (!t.test) {
                val worker = firstOrNull { it.via == Via.WORKER && it.host.endsWith(".workers.dev") }
                val relay = firstOrNull { it.via == Via.CF }
                if (relay != null) add(relay.copy(port = 8443))
                if (worker != null) add(worker.copy(port = 8443))
                if (config.allowCfFallback80 && config.cfEnabled) {
                    val relays = filter { it.via == Via.CF && it.port == 443 }
                    for (item in relays) add(item.copy(secure = false, port = 80))
                }
            }
        }
        val now = System.nanoTime()
        return list.distinct().filter {
            val pause = cooling[t to it]
            pause == null || pause.until <= now || (refresh && !pause.rateLimited)
        }
    }

    private fun fail(t: Target, route: Route, e: Exception? = null) {
        if (closed) return
        val seconds = if ((e as? WsHandshakeException)?.status == 429) 90L else 20L
        cooling[t to route] = Cooldown(System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds), seconds == 90L)
        if (route.via == Via.WEB && route.host != route.sni) guard.markFailure(t.dc, t.media)
        route.base?.let {
            if (seconds == 90L) store.mark429(it)
            else if (!config.allowCfFallback80 || route.plainRelay) store.markTimeout(it)
        }
        stats.wsErrors.incrementAndGet()
        log.d("${t.label} • ${route.title} • " +
            if (e is WsHandshakeException) "HTTP ${e.status}" else e?.javaClass?.simpleName.orEmpty())
    }

    private fun discover(t: Target, refresh: Boolean): Verified? {
        val (fallback, normal) = candidates(t, refresh).partition { it.plainRelay }
        val allowed = fallback.isNotEmpty() && config.cfEnabled && config.allowCfFallback80
        // Never race an unverified public relay against a working TLS route.
        // On an opted-in network cap the first pass, then try port 80 only
        // after closing every unsuccessful primary probe.
        val primary = race(t, normal, if (allowed) 2600 else 5600)
        if (closed || primary != null || !allowed) return primary
        val available = store.domains().filterNot(store::isCooling).toSet()
        return race(t, fallback.filter { it.base in available }, 3500)
    }

    private fun race(t: Target, routes: List<Route>, budgetMs: Long): Verified? {
        if (routes.isEmpty() || closed) return null
        val winner = AtomicReference<Verified?>()
        val done = CountDownLatch(1)
        val remaining = AtomicInteger(routes.size)
        val sockets = routes.map { Socket() }
        pending.addAll(sockets)
        val tasks = mutableListOf<java.util.concurrent.Future<*>>()
        try {
            routes.forEachIndexed { index, route ->
                // Give a direct secure connection a head start, then overlap
                // independent alternatives instead of adding their timeouts.
                val delay = when {
                    index == 0 -> 0L
                    route.plainRelay -> 150L * index
                    else -> 270L + (index - 1) * 145L
                }
                val socket = sockets[index]
                val executor = if (route.plainRelay) fallbackProbes else probes
                tasks += executor.schedule({
                    if (closed || done.count == 0L) return@schedule
                    val start = System.nanoTime()
                    try {
                        route.dial(socket, 2700).use { up ->
                            up.timeout(2300)
                            TelegramProbe.run(t.signed, up::send, up::read)
                        }
                        val ms = (System.nanoTime() - start) / 1_000_000
                        if (!closed && winner.compareAndSet(null, Verified(t, route, ms))) done.countDown()
                    } catch (e: Exception) {
                        if (done.count != 0L && !closed) fail(t, route, e)
                    } finally {
                        if (remaining.decrementAndGet() == 0) done.countDown()
                    }
                }, delay, TimeUnit.MILLISECONDS)
            }
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
            while (!closed && System.nanoTime() < end && !done.await(100, TimeUnit.MILLISECONDS)) {
                // Bounded wait so stop/network changes interrupt discovery too.
            }
            return winner.get()
        } finally {
            done.countDown()
            tasks.forEach { it.cancel(false) }
            sockets.forEach { runCatching { it.close() }; pending.remove(it) }
        }
    }

    private fun choose(t: Target, refresh: Boolean = false): Verified? {
        val requested = System.nanoTime()
        val slot = slots.computeIfAbsent(t) { Slot() }
        synchronized(slot) {
            if (closed) return null
            val now = System.nanoTime()
            val old = slot.selected
            // A client and the UI may request the same target concurrently.
            // Reuse a discovery that completed while this call was waiting.
            if (slot.completed >= requested) return old
            if (!refresh && old != null && now < old.until) return old
            if (!refresh && now < slot.retryAt) return null
            if (refresh) slot.checked = null
            val result = discover(t, refresh)
            slot.completed = System.nanoTime()
            slot.checked = result?.let { PathCheck(it.route.title, it.ms) }
            if (closed) return null
            if (result == null) {
                slot.retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                slot.selected = null
                old?.stop()
                stats.routeFailures.incrementAndGet()
                log.w("${t.label} • нет ответа Telegram")
                return null
            }
            slot.retryAt = 0L
            val route = result.route
            cooling.remove(t to route)
            if (route.via == Via.WEB) guard.markSuccess(t.dc, t.media)
            route.base?.let { store.markSuccess(it, result.ms) }
            log.i("${t.label} • ${route.title} • ответ за ${result.ms} мс")
            slot.selected = result
            old?.stop()
            if (closed) { result.stop(); return null }
            result.warm()
            return result
        }
    }

    fun lastCheck(t: Target): PathCheck? = slots[t]?.checked

    fun check(t: Target): PathCheck? =
        choose(t, refresh = true)?.let { PathCheck(it.route.title, it.ms) }

    fun invalidate(t: Target, route: Route, reason: Exception? = null) {
        val slot = slots[t] ?: return
        synchronized(slot) {
            val item = slot.selected ?: return
            if (item.route !== route) return
            slot.selected = null
            slot.checked = null
            item.stop()
            fail(t, route, reason)
        }
    }

    /** No transport state has been consumed on the client when setup fails. */
    fun open(t: Target, init: ByteArray): Pair<Route, Uplink>? {
        repeat(2) {
            val selected = choose(t) ?: return null
            try {
                return selected.route to selected.connect(init)
            } catch (e: Exception) {
                invalidate(t, selected.route, e)
            }
        }
        return null
    }

    override fun close() {
        closed = true
        probes.shutdownNow()
        fallbackProbes.shutdownNow()
        pending.toList().forEach { runCatching { it.close() } }
        slots.values.forEach { it.selected?.stop() }
    }
}
