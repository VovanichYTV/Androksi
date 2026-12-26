package com.androksi.core

import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.abs

/**
 * End-to-end test of the actual proxy and the upstream, including a separate
 * dial after route discovery. The throwaway local secret, listener, pools and
 * counters are isolated from the user's Telegram session.
 */
internal class ConnectionCheck(config: ProxyConfig, cached: List<String> = emptyList()) : Closeable {
    private val probeConfig = config.copy(
        host = "127.0.0.1", port = 0, secretHex = generateSecretHex(),
        fakeTlsDomain = "", verbose = false, wsPoolSize = 0,
    )
    private val core = ProxyCore(probeConfig)

    init {
        core.cfStore.loadCached(cached)
        try {
            core.start(checkOnStart = false)
        } catch (e: Exception) {
            core.shutdown()
            throw e
        }
    }

    /** Retrying this synthetic request cannot duplicate any user traffic. */
    fun run(signedDc: Int): PathCheck? {
        require(abs(signedDc) in 1..5)
        val target = Target(abs(signedDc), signedDc < 0)
        val start = System.nanoTime()
        repeat(2) { attempt ->
            if (!core.running) return null
            try {
                Socket().use { socket ->
                    socket.tcpNoDelay = true
                    socket.soTimeout = 13500
                    socket.connect(InetSocketAddress("127.0.0.1", core.boundPort), 1250)
                    TelegramProbe.run(signedDc, socket.getOutputStream()::write,
                        socket.getInputStream()::read, probeConfig.secretBytes)
                }
                val route = core.lastCheck(target) ?: return null
                return PathCheck(route.via, (System.nanoTime() - start) / 1_000_000)
            } catch (_: Exception) {
                if (attempt != 0 || !core.running) return null
                // Allow a failed lookup's short backoff to expire.
                Thread.sleep(2100)
            }
        }
        return null
    }

    override fun close() = core.shutdown()
}
