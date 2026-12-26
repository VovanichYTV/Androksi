package com.androksi.core

import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

class LiveKwsProbeTest {
    @Test fun directAndMediaWebSocketsReturnMatchingNonce() {
        Assume.assumeTrue(System.getenv("LIVE_TELEGRAM") == "1")
        for (dc in listOf(2, -4)) {
            val name = DcTable.wsDomains(kotlin.math.abs(dc), dc < 0).first()
            val route = Route(Via.WEB, "149.154.167.220", name)
            route.dial().use { up ->
                up.timeout(4000)
                TelegramProbe.run(dc, up::send, up::read)
            }
        }
    }
}
