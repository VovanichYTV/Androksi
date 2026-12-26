package com.androksi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.net.Socket

class LiveTelegramTest {
    @Test fun bothDirectionsThroughListener() {
        Assume.assumeTrue(System.getenv("LIVE_TELEGRAM") == "1")
        val config = ProxyConfig(port = 0, secretHex = generateSecretHex(), verbose = true)
        val core = ProxyCore(config)
        core.log.listener = { println(it.message) }
        core.start()
        try {
            for (dc in listOf(2, -4, 4, -2, 1, 3, 5)) {
                Socket("127.0.0.1", core.boundPort).use { client ->
                    client.soTimeout = 14000
                    TelegramProbe.run(dc, { client.getOutputStream().write(it) },
                        { client.getInputStream().read(it) }, config.secretBytes)
                    println("Verified resPQ, DC $dc")
                }
            }
            assertEquals(7, core.stats.connectionsTotal.get())
            assertTrue(core.stats.bytesDown.get() > 0L)
            assertTrue(core.log.snapshot().none { it.message.contains(config.secretHex) })
        } finally { core.shutdown() }
    }
    @Test fun allCentersWorkThroughIsolatedDiagnosticProxy() {
        Assume.assumeTrue(System.getenv("LIVE_TELEGRAM") == "1")
        val config = ProxyConfig(secretHex = generateSecretHex(), fakeTlsDomain = "example.com")
        ConnectionCheck(config).use { client ->
            for (dc in 1..5) {
                for (signed in listOf(dc, -dc)) {
                    val check = client.run(signed)
                    println("DC $signed -> $check")
                    assertTrue("No verified reply for $signed", check != null)
                }
            }
        }
    }
}
