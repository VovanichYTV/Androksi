package com.androksi.core

import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Interoperate with a separately implemented Python client using cryptography. */
class CoreRelayOracleTest {
    @Test fun independentClientChecksChatAndMediaReplies() {
        Assume.assumeTrue(System.getenv("DD_ORACLE") == "1")
        val coreConfig = ProxyConfig(port = 0, secretHex = generateSecretHex(), wsPoolSize = 0)
        val core = ProxyCore(coreConfig)
        val script = java.io.File(javaClass.getResource("/reference_client.py")!!.toURI())
        core.start()
        try {
            val proc = ProcessBuilder(System.getenv("PYTHON") ?: "python",
                script.absolutePath, core.boundPort.toString()).redirectErrorStream(true).start()
            proc.outputStream.bufferedWriter().use { it.write(coreConfig.secretHex + "\n") }
            if (!proc.waitFor(35, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                fail("Independent client timed out")
            }
            val result = proc.inputStream.bufferedReader().use { it.readText() }
            assertEquals(result, 0, proc.exitValue())
            assertTrue(result, "Verified 2" in result && "Verified -4" in result)
        } finally { core.shutdown() }
    }
}
