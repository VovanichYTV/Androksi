package com.androksi.core

/** Telegram datacenter table and WS domain naming (proxy/utils.py). */
object DcTable {

    /** Direct TCP fallback targets (plain TCP to DC on 443). */
    val DC_DEFAULT_IPS: Map<Int, String> = mapOf(
        1 to "149.154.175.50",
        2 to "149.154.167.51",
        3 to "149.154.175.100",
        4 to "149.154.167.91",
        5 to "149.154.171.5",
        203 to "91.105.192.100",
    )

    val DC_TEST_IPS: Map<Int, String> = mapOf(
        1 to "149.154.175.10",
        2 to "149.154.167.40",
        3 to "149.154.175.117",
    )

    /**
     * WS frontends: kwsN.web.telegram.org resolves to these IPs (observed).
     * Used as hardcoded dial targets so the proxy works even when DNS for
     * telegram.org is polluted; DNS resolution is the fallback.
     */
    val KWS_FRONTEND_IPS: Map<Int, String> = mapOf(
        1 to "149.154.174.100",
        2 to "149.154.167.220",
        3 to "149.154.174.100",
        4 to "149.154.167.220",
        5 to "149.154.170.100",
        203 to "149.154.167.220",
    )

    const val WS_PATH = "/apiws"
    const val WS_PATH_TEST = "/apiws_test"

    fun wsDomains(dc: Int, isMedia: Boolean): List<String> {
        val effective = if (dc == 203) 2 else dc
        return if (isMedia) {
            listOf("kws$effective-1.web.telegram.org", "kws$effective.web.telegram.org")
        } else {
            listOf("kws$effective.web.telegram.org")
        }
    }
}

/** Runtime configuration of the proxy core. */
data class ProxyConfig(
    val host: String = "127.0.0.1",
    val port: Int = 1443,
    /** 32 hex chars (16 bytes). */
    val secretHex: String,
    /** Try Cloudflare-proxied domains when direct WS fails. */
    val cfEnabled: Boolean = true,
    /** User-supplied CF domains, tried before the fetched list. */
    val cfUserDomains: List<String> = emptyList(),
    /** User-deployed Cloudflare Worker domains (route /apiws?dst=..&dc=..). */
    val cfWorkerDomains: List<String> = emptyList(),
    /** Override the WS frontend IP per DC (dc -> IP). Empty = use defaults. */
    val dcFrontendOverrides: Map<Int, String> = emptyMap(),
    val verbose: Boolean = false,
    /** Route everything to Telegram test DCs. */
    val forceTestDc: Boolean = false,
    /** Bridge read chunk size in KiB (Flowseal "buffer"). */
    val bufferKb: Int = 64,
    /** Max idle WebSocket connections per (DC, media) pool slot. */
    val wsPoolSize: Int = 2,
    /** Opt into CF WebSocket port 80 only after the normal routes have failed. */
    val allowCfFallback80: Boolean = false,
    /** Max in-memory log size in MiB. */
    val maxLogMb: Int = 5,
    /**
     * Fake TLS ("ee" secret) masking domain, e.g. "www.microsoft.com".
     * Empty = plain dd mode. When set, only ee clients are accepted.
     */
    val fakeTlsDomain: String = "",
) {
    val secretBytes: ByteArray by lazy {
        requireNotNull(hexToBytes(secretHex)?.takeIf { it.size == 16 }) { "Invalid proxy secret" }
    }

    /** Bridge read chunk in bytes. */
    val bufferBytes: Int get() = bufferKb.coerceIn(16, 128) * 1024

    /** The masking domain to use, or null when Fake TLS is off. */
    val fakeTlsDomainOrNull: String? get() = fakeTlsDomain.trim().takeIf { it.isNotEmpty() }

    /** Connection link for the client, ee-flavoured when Fake TLS is on. */
    fun proxyLink(): String {
        val ftls = fakeTlsDomainOrNull
        val secret = if (ftls != null) FakeTls.eeSecret(secretHex, ftls) else "dd$secretHex"
        return "tg://proxy?server=$host&port=$port&secret=$secret"
    }
}