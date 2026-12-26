package com.androksi.core

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Cloudflare-proxied domain pool used as fallback when direct WS to
 * kwsN.web.telegram.org fails. Domain lists are obfuscated upstream
 * (Caesar-style shift); decoding mirrors config.py::_dd.
 *
 * Sources, in priority order:
 *   1. user-supplied domains (settings)
 *   2. last-known-good remote list (persisted by the Android layer)
 *   3. built-in list shipped with the app
 * The remote list (Flowseal's cfproxy-domains.txt) is refreshed in background.
 */
class CfDomainStore(private val log: ProxyLog) {

    companion object {
        const val DOMAINS_URL =
            "https://raw.githubusercontent.com/Flowseal/tg-ws-proxy/main/.github/cfproxy-domains.txt"

        /** Built-in encoded list (same as .github/cfproxy-domains.txt at 1.12.0). */
        val BUNDLED_ENC = listOf(
            "virkgj.com", "vmmzovy.com", "mkuosckvso.com", "zaewayzmplad.com",
            "twdmbzcm.com", "awzwsldi.com", "clngqrflngqin.com", "tjacxbqtj.com",
            "bxaxtxmrw.com", "dmohrsgmohcrwb.com", "vwbmtmoi.com", "khgrre.com",
            "ulihssf.com", "tmhqsdqmfpmk.com", "xwuwoqbm.com", "orgcnunpj.com",
            "zhkuldz.com", "zypoljnslxa.com", "efabnxaowuzs.com", "zaftuzsftqdq.com",
        )

        private const val COOLDOWN_429_MS = 45_000L
        private const val COOLDOWN_429_MAX_MS = 300_000L
        private const val COOLDOWN_TIMEOUT_MS = 30_000L
        private const val MIN_VALID_DOMAINS = 3
    }

    /** Caesar-shift decoder from the reference (_dd). */
    fun decodeDomain(s: String): String {
        if (!s.endsWith(".com")) return s
        val part = s.dropLast(4)
        val n = part.count { it.isLetter() }
        val sb = StringBuilder()
        for (c in part) {
            if (c.isLetter()) {
                val base = if (c > '`') 'a' else 'A'
                val shifted = (((c.code - base.code - n) % 26) + 26) % 26 + base.code
                sb.append(shifted.toChar())
            } else {
                sb.append(c)
            }
        }
        // Decoded domains carry the .co.uk suffix upstream.
        return sb.toString() + ".co.uk"
    }

    fun isValidDomain(d: String): Boolean {
        if (d.isEmpty() || d.length > 253) return false
        if (d.startsWith(".") || d.endsWith(".")) return false
        return d.split(".").all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' } && !label.startsWith("-") && !label.endsWith("-")
        }
    }

    fun normalize(raw: String): String? {
        val d = decodeDomain(raw.trim().lowercase()).trim()
        return if (isValidDomain(d)) d else null
    }

    @Volatile var userDomains: List<String> = emptyList()
        set(value) {
            field = value.map { it.trim().lowercase() }.filter(::isValidDomain).distinct()
        }

    @Volatile var activeDomain: String? = null

    @Volatile private var remoteDomains: List<String> = emptyList()

    private val bundled: List<String> by lazy {
        BUNDLED_ENC.mapNotNull { normalize(it) }
    }

    private data class Cooldown(val until: Long, val strikes: Int)

    private val cooldowns = ConcurrentHashMap<String, Cooldown>()

    /**
     * Per-domain quality signal: measured handshake latency (EWMA), recent
     * failure count and last-use timestamp. Used to rank relays and spread
     * load instead of pinning everything to a single domain.
     */
    private class DomainStats {
        @Volatile var latencyEwmaMs: Double = -1.0
        @Volatile var failures: Int = 0
        @Volatile var lastUsedMs: Long = 0L
    }

    private val domainStats = ConcurrentHashMap<String, DomainStats>()

    private fun statsOf(d: String): DomainStats = domainStats.getOrPut(d) { DomainStats() }

    /** Current effective list (user + remote + bundled, deduplicated). */
    fun domains(): List<String> {
        val seen = LinkedHashSet<String>()
        seen.addAll(userDomains)
        seen.addAll(remoteDomains)
        seen.addAll(bundled)
        return seen.toList()
    }

    fun availableCount(): Int = domains().count { !isCooling(it) }

    internal fun isCooling(domain: String): Boolean {
        val c = cooldowns[domain] ?: return false
        if (c.until < System.currentTimeMillis()) {
            cooldowns.remove(domain)
            return false
        }
        return true
    }

    /**
     * Domains to try for a DC.
     *
     * Stick to the last-known-good domain first — it is proven to work on this
     * network, and hammering the whole pool (rotating across every relay) only
     * reaches half-broken ones that accept the WebSocket but never deliver data.
     * Fallbacks are spread by fewest recent failures (randomized among ties) so
     * a broken relay sinks instead of being retried constantly. Domains in
     * cooldown are skipped until their wait time elapses.
     */
    fun orderedForDial(): List<String> {
        val available = domains().filter { !isCooling(it) }
        if (available.isEmpty()) return emptyList()
        val active = activeDomain
        val result = ArrayList<String>(available.size)
        if (active != null && available.contains(active)) {
            result.add(active)
        }
        val fallback = available.filter { it != active }
            .shuffled()
            .sortedBy { d -> domainStats[d]?.failures ?: 0 }
        result.addAll(fallback.sortedBy { it !in userDomains })
        return result
    }

    fun markSuccess(domain: String, latencyMs: Long = -1) {
        val s = statsOf(domain)
        s.failures = 0
        s.lastUsedMs = System.currentTimeMillis()
        if (latencyMs in 1..60_000) {
            s.latencyEwmaMs = if (s.latencyEwmaMs < 0) latencyMs.toDouble()
            else 0.7 * s.latencyEwmaMs + 0.3 * latencyMs
        }
        cooldowns.remove(domain)
        activeDomain = domain
    }

    fun mark429(domain: String) {
        statsOf(domain).failures++
        synchronized(cooldowns) {
            val prev = cooldowns[domain]
            val strikes = (prev?.strikes ?: 0) + 1
            val ms = minOf(COOLDOWN_429_MS * strikes, COOLDOWN_429_MAX_MS)
            cooldowns[domain] = Cooldown(System.currentTimeMillis() + ms, strikes)
        }
        log.w("Cloudflare • превышен лимит запросов")
    }

    fun networkChanged() {
        cooldowns.clear()
        domainStats.clear()
        activeDomain = null
    }

    fun markTimeout(domain: String) {
        statsOf(domain).failures++
        cooldowns.putIfAbsent(domain, Cooldown(System.currentTimeMillis() + COOLDOWN_TIMEOUT_MS, 1))
    }

    /**
     * Fetch the fresh domain list from GitHub (background thread).
     * @param onUpdated called with the merged list when it changed; persist it.
     */
    fun refreshRemote(onUpdated: (List<String>) -> Unit): Boolean {
        val conn = URL(DOMAINS_URL).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "Androksi/2.0")
            if (conn.responseCode != 200) return false
            val list = conn.inputStream.bufferedReader().useLines { lines ->
                lines.take(160).filter { !it.startsWith("#") }.mapNotNull { normalize(it) }.distinct().toList()
            }
            if (list.size < MIN_VALID_DOMAINS) return false
            remoteDomains = list
            onUpdated(list)
            log.d("Cloudflare • получено доменов: " + list.size)
            true
        } catch (_: Exception) {
            log.d("Список Cloudflare недоступен. Использую сохранённые адреса.")
            false
        } finally {
            conn.disconnect()
        }
    }

    /** Restore a previously cached remote list. */
    fun loadCached(cached: List<String>) {
        remoteDomains = cached.filter(::isValidDomain).distinct()
    }
}