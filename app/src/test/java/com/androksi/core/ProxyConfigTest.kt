package com.androksi.core

import org.junit.Assert.*
import org.junit.Test

class ProxyConfigTest {
    @Test fun freshSettingsProduceALoopbackOnlyTelegramLink() {
        val hex = generateSecretHex()
        val config = ProxyConfig(secretHex = hex)
        assertTrue(config.secretHex.matches(Regex("[a-f0-9]{32}")))
        assertEquals("tg://proxy?server=127.0.0.1&port=1443&secret=dd$hex", config.proxyLink())
        assertFalse(config.allowCfFallback80)
        val external = ProxyCore(config.copy(host = "0.0.0.0"))
        try { assertThrows(IllegalArgumentException::class.java) { external.start() } }
        finally { external.shutdown() }
    }
}
