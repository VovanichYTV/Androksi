package com.androksi.core

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** One local MTProto listener, no VPN or root. Each service run owns a core. */
class ProxyCore(
    private val config: ProxyConfig,
    val log: ProxyLog = ProxyLog(),
    val stats: ProxyStats = ProxyStats(),
    val cfStore: CfDomainStore = CfDomainStore(log),
    private val onCfDomainsUpdated: ((List<String>) -> Unit)? = null,
) {
    companion object {
        internal val fakeTlsReplayCache = FakeTls.ReplayCache()
        internal fun workerPath(dc: Int, dstIp: String) = "/apiws?dst=$dstIp&dc=$dc"
    }

    internal var routeOverride: ((Target) -> List<Route>)? = null
    @Volatile private var routes: RoutePlanner? = null
    @Volatile var running = false
        private set
    @Volatile var boundPort = -1
        private set
    private var listener: ServerSocket? = null
    private val sessions = java.util.concurrent.ThreadPoolExecutor(
        0, 48, 30, TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
        java.util.concurrent.ThreadFactory { Thread(it, "androksi-client").apply { isDaemon = true } },
    )
    private val lastRejectedLog = AtomicLong(0)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val upstreams = ConcurrentHashMap.newKeySet<Uplink>()
    private val timers = ScheduledThreadPoolExecutor(2) {
        Thread(it, "androksi-timer").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val pingWorkers = java.util.concurrent.Executors.newFixedThreadPool(2) {
        Thread(it, "androksi-ping").apply { isDaemon = true }
    }

    @Volatile var checking = false
        private set
    // Also reflect a later successful client discovery after an initial
    // outage. A result from a previous network must never be shown.
    internal fun lastCheck(t: Target): PathCheck? = routes?.lastCheck(t)
    val chatCheck: PathCheck? get() = routes?.lastCheck(Target(2, false))
    val mediaCheck: PathCheck? get() = routes?.lastCheck(Target(4, true))
    @Volatile var checked = false
        private set

    private fun planner() = RoutePlanner(config, cfStore, stats, log, routeOverride)

    @Synchronized fun start(checkOnStart: Boolean = true) {
        if (running) return
        require(config.host == "127.0.0.1")
        require(config.secretBytes.size == 16)
        log.verbose = config.verbose
        cfStore.userDomains = config.cfUserDomains
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(config.host, config.port), 64)
        } catch (e: Exception) {
            server.close()
            throw e
        }
        listener = server
        routes = planner()
        boundPort = server.localPort
        running = true
        log.i("Локальный прокси • 127.0.0.1:$boundPort")
        thread(isDaemon = true, name = "androksi-accept") { acceptLoop(server) }
        if (config.cfEnabled && onCfDomainsUpdated != null) {
            thread(isDaemon = true, name = "androksi-list") {
                cfStore.refreshRemote { if (running) onCfDomainsUpdated.invoke(it) }
            }
        }
        if (checkOnStart && routeOverride == null) checkRoutes()
    }

    /** Test two common Telegram paths with fresh nonces, outside traffic counters. */
    @Synchronized fun checkRoutes() {
        val current = routes ?: return
        if (!running || checking) return
        checking = true
        checked = false
        val remaining = java.util.concurrent.atomic.AtomicInteger(2)
        for (t in listOf(Target(2, false), Target(4, true))) {
            thread(isDaemon = true, name = "androksi-check") {
                runCatching { current.check(t) }
                synchronized(this) {
                    if (routes === current) {
                        if (remaining.decrementAndGet() == 0) {
                            checked = true
                            checking = false
                        }
                    }
                }
            }
        }
    }

    @Synchronized fun networkChanged(online: Boolean) {
        if (!running) return
        val old = routes
        routes = if (online) planner() else null
        checking = false
        checked = false
        closeConnections()
        old?.close()
        cfStore.networkChanged()
        log.i(if (online) "Сеть изменилась • проверяю соединение" else "Нет подключения к сети")
        if (online) checkRoutes()
    }

    private fun closeConnections() {
        clients.toList().forEach { runCatching { it.close() } }
        upstreams.toList().forEach { it.close() }
    }

    @Synchronized fun stop() {
        running = false
        val old = routes
        routes = null
        runCatching { listener?.close() }
        listener = null
        boundPort = -1
        closeConnections()
        old?.close()
        checking = false
        if (old != null) log.i("Прокси остановлен")
    }

    fun shutdown() {
        stop()
        timers.shutdownNow()
        pingWorkers.shutdownNow()
        sessions.shutdownNow()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed && running) {
            val client = try { server.accept() } catch (_: IOException) {
                if (running && !server.isClosed) Thread.sleep(250)
                continue
            }
            val planner = routes
            if (clients.size >= 48 || planner == null || !running) {
                runCatching { client.close() }
                if (running) Thread.sleep(80)
                continue
            }
            clients.add(client)
            try {
                sessions.execute {
                    try {
                        if (planner === routes) handle(client, planner)
                    } catch (e: Exception) {
                        if (running && !client.isClosed) log.d("Сеанс завершён • ${e.javaClass.simpleName}")
                    } finally {
                        runCatching { client.close() }
                        clients.remove(client)
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                clients.remove(client)
                runCatching { client.close() }
            }
        }
    }

    /**
     * Telegram can keep polling obsolete entries with another secret on the
     * same loopback port. An immediate RST triggers a tight reconnect loop.
     * Hold only the rejected stream briefly. No outbound traffic and no
     * delay on any authenticated stream, even from the same IP.
     */
    private fun reject(client: Socket, reason: String) {
        stats.connectionsBad.incrementAndGet()
        val now = System.nanoTime()
        val last = lastRejectedLog.get()
        if ((last == 0L || now - last > 60_000_000_000L) && lastRejectedLog.compareAndSet(last, now)) {
            log.i("Локальная проверка отклонена • $reason. Проверьте прежние записи прокси.")
        }
        client.soTimeout = 2400
        val deadline = now + 2_400_000_000L
        val buffer = ByteArray(1024)
        var budget = 8192
        try {
            while (running && budget > 0) {
                val remaining = (deadline - System.nanoTime()) / 1_000_000
                if (remaining <= 0) break
                client.soTimeout = remaining.toInt()
                val n = client.getInputStream().read(buffer)
                if (n <= 0) break
                budget -= n
            }
        } catch (_: IOException) { }
    }

    private fun handle(client: Socket, planner: RoutePlanner) {
        client.tcpNoDelay = true
        client.soTimeout = 8000
        var channel: ClientChannel = SocketChannel(client)
        // The listener is loopback-only. Invalid local clients never cause
        // outbound connections, including when using the optional ee secret.
        if (config.fakeTlsDomain.isNotBlank()) {
            val header = channel.readExactly(5)
            val len = ((header[3].toInt() and 255) shl 8) or (header[4].toInt() and 255)
            if ((header[0].toInt() and 255) != FakeTls.RECORD_HANDSHAKE || len !in 40..16384)
                return reject(client, "ожидается ee")
            val hello = header + channel.readExactly(len)
            val auth = FakeTls.verifyClientHello(hello, config.secretBytes) ?: return reject(client, "неверный ee")
            if (!fakeTlsReplayCache.firstSeen(auth.clientRandom)) return
            channel.write(FakeTls.buildServerHello(config.secretBytes, auth.clientRandom,
                auth.sessionId, FakeTls.parseClientHello(hello)))
            channel = FakeTlsChannel(client)
        }
        val handshake = channel.readExactly(64)
        val parsed = MtProtoHandshake.parse(handshake, config.secretBytes)
            ?: return reject(client, when {
                handshake[0] == 22.toByte() && handshake[1] == 3.toByte() -> "другой режим TLS"
                MtProtoHandshake.looksLikeHttp(handshake) -> "запрос HTTP"
                else -> "другой секрет или протокол"
            })
        val test = config.forceTestDc || parsed.dc >= 10000
        val dc = if (parsed.dc >= 10000) parsed.dc - 10000 else parsed.dc
        if (dc !in (if (test) DcTable.DC_TEST_IPS else DcTable.DC_DEFAULT_IPS)) return reject(client, "неизвестный DC")
        val target = Target(dc, parsed.isMedia, test)
        val init = MtProtoHandshake.generateRelayInit(parsed.protoTag, target.signed)
        val ctx = CryptoCtx(parsed.clientDecPrekeyIv, config.secretBytes, init)
        val type = MsgSplitter.protoTagToType(parsed.protoTag)
        client.soTimeout = 0
        stats.connectionsTotal.incrementAndGet()
        stats.connectionsActive.incrementAndGet()
        try {
            val (route, up) = planner.open(target, init) ?: return
            upstreams.add(up)
            try {
                if (routes !== planner || client.isClosed) return
                when (route.via) {
                    Via.WEB -> stats.connectionsWs
                    Via.CF -> stats.connectionsCf
                    Via.WORKER -> stats.connectionsWorker
                    Via.TCP -> stats.connectionsTcp
                }.incrementAndGet()
                bridge(channel, up, ctx, type, target, route, planner)
            } finally {
                up.close()
                upstreams.remove(up)
            }
        } finally {
            stats.connectionsActive.decrementAndGet()
        }
    }

    /**
     * The handler pumps downloads. One other thread pumps uploads. Both block
     * on I/O without periodic socket read exceptions. Closing either end
     * interrupts the other. After a user packet has left the phone, only
     * Telegram can safely decide whether to retry it.
     */
    private fun bridge(
        channel: ClientChannel, up: Uplink, ctx: CryptoCtx, type: Int,
        target: Target, route: Route, planner: RoutePlanner,
    ) {
        val finished = AtomicBoolean()
        val sent = AtomicLong(0L)
        val answered = AtomicBoolean()
        val pingInFlight = AtomicBoolean()
        val lastPing = AtomicLong(0L)
        val ws = up.ws
        val chunkSize = config.bufferBytes
        val label = "${target.label} • ${route.title}"
        fun finish() {
            if (finished.compareAndSet(false, true)) {
                channel.close()
                up.close()
            }
        }

        val watchdog = timers.scheduleWithFixedDelay({
            if (!finished.get()) {
                val now = System.nanoTime()
                val first = sent.get()
                val waiting = !answered.get() && first != 0L && now - first > 7_000_000_000L
                val idle = if (ws != null) now - ws.lastRead else 0L
                if (waiting || idle > 75_000_000_000L) {
                    finish()
                    planner.invalidate(target, route)
                    log.w("$label • нет ответа, повторный выбор маршрута")
                } else if (ws != null && idle > 22_000_000_000L &&
                    now - lastPing.get() > 19_000_000_000L && pingInFlight.compareAndSet(false, true)) {
                    lastPing.set(now)
                    pingWorkers.execute {
                        try { ws.sendPing() } catch (_: Exception) { finish() }
                        finally { pingInFlight.set(false) }
                    }
                }
            }
        }, 3, 5, TimeUnit.SECONDS)

        thread(isDaemon = true, name = "androksi-upload") {
            try {
                val buf = ByteArray(chunkSize)
                val plain = ByteArray(chunkSize)
                val splitter = if (ws == null) null else MsgSplitter(type)
                while (!finished.get()) {
                    val n = channel.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    ctx.cltDec.updateInto(buf, plain, n)
                    ctx.tgEnc.updateInto(plain, buf, n)
                    if (splitter != null && ws != null) {
                        val parts = splitter.split(buf, plain, n)
                        if (parts.isEmpty()) continue
                        sent.compareAndSet(0, System.nanoTime())
                        ws.sendBatch(parts)
                        stats.bytesUp.addAndGet(parts.sumOf { it.size.toLong() })
                    } else {
                        sent.compareAndSet(0, System.nanoTime())
                        up.writeTcp(buf, n)
                        stats.bytesUp.addAndGet(n.toLong())
                    }
                }
            } catch (e: Exception) {
                if (!finished.get()) log.d("$label • отправка • ${e.javaClass.simpleName}")
            } finally { finish() }
        }
        try {
            val buf = ByteArray(chunkSize)
            val plain = ByteArray(chunkSize)
            while (!finished.get()) {
                val n = up.read(buf)
                if (n <= 0) break
                ctx.tgDec.updateInto(buf, plain, n)
                ctx.cltEnc.updateInto(plain, buf, n)
                channel.write(buf, n)
                stats.bytesDown.addAndGet(n.toLong())
                if (answered.compareAndSet(false, true)) {
                    stats.responding.incrementAndGet()
                    if (target.media) stats.respondingMedia.incrementAndGet()
                    stats.lastRoute = label
                    stats.lastReplyMs = (System.nanoTime() - sent.get()).coerceAtLeast(0) / 1_000_000
                    log.i("$label • первый ответ ${stats.lastReplyMs} мс")
                }
            }
        } finally {
            watchdog.cancel(false)
            val remoteFailure = !finished.get() && !answered.get() && sent.get() != 0L
            finish()
            if (answered.get()) {
                stats.responding.decrementAndGet()
                if (target.media) stats.respondingMedia.decrementAndGet()
            } else if (remoteFailure && routes === planner) planner.invalidate(target, route)
        }
    }
}
