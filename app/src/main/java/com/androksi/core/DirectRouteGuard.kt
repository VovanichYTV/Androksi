package com.androksi.core

import java.util.concurrent.ConcurrentHashMap

/**
 * Circuit breaker for the direct (kws frontend) route, per (DC, media).
 *
 * On blocked mobile networks, dials to Telegram DC frontends hang until the
 * timeout instead of failing fast; retrying the direct route for every client
 * connection wastes 5-30 seconds per session. The guard remembers recent
 * direct-route failures and lets new connections go straight to the Cloudflare
 * fallback until the cooldown expires — then the direct route is probed again
 * (the network may have changed, e.g. the user switched to Wi-Fi).
 *
 * The cooldown grows exponentially with consecutive failures
 * (30s → 60s → 120s → 240s → 300s cap) and resets on success.
 *
 * The [now] supplier is injectable for tests.
 */
class DirectRouteGuard(
    private val now: () -> Long = System::currentTimeMillis,
) {

    companion object {
        const val BASE_COOLDOWN_MS = 30_000L
        const val MAX_COOLDOWN_MS = 300_000L
    }

    /** Optional callback fired on every state change (used for persistence). */
    var onChange: ((Map<String, Long>) -> Unit)? = null

    private class State {
        var until: Long = 0L
        var consecutiveFailures: Int = 0
    }

    private val states = ConcurrentHashMap<String, State>()

    private fun key(dc: Int, isMedia: Boolean) = "$dc:$isMedia"

    /** True when the direct route for this DC is in a failure cooldown. */
    fun isBlocked(dc: Int, isMedia: Boolean): Boolean {
        val s = states[key(dc, isMedia)] ?: return false
        return s.until > now()
    }

    /** Direct route succeeded — clear the cooldown for this DC. */
    fun markSuccess(dc: Int, isMedia: Boolean) {
        states.remove(key(dc, isMedia))
        onChange?.invoke(snapshot())
    }

    /** Direct route failed — start/extend the cooldown (exponential). */
    fun markFailure(dc: Int, isMedia: Boolean) {
        val s = states.getOrPut(key(dc, isMedia)) { State() }
        synchronized(s) {
            s.consecutiveFailures++
            val shift = minOf(s.consecutiveFailures - 1, 4)
            val cooldown = minOf(BASE_COOLDOWN_MS shl shift, MAX_COOLDOWN_MS)
            s.until = now() + cooldown
        }
        onChange?.invoke(snapshot())
    }

    /** Remaining cooldown in milliseconds (0 when not blocked) — for logs. */
    fun blockedForMs(dc: Int, isMedia: Boolean): Long {
        val s = states[key(dc, isMedia)] ?: return 0L
        return maxOf(0L, s.until - now())
    }

    /** Clear all state (e.g. on settings change). */
    fun reset() = states.clear()

    /**
     * Active cooldowns ("dc:isMedia" -> expiry ms) for persisting across app
     * restarts, so a blocked network isn't re-probed (and the first client
     * connection isn't slowed by a hanging direct dial) right after startup.
     */
    fun snapshot(): Map<String, Long> {
        val t = now()
        val out = HashMap<String, Long>()
        for ((k, s) in states) {
            synchronized(s) { if (s.until > t) out[k] = s.until }
        }
        return out
    }

    /** Restore cooldowns from a previous session; expired entries are dropped. */
    fun restore(map: Map<String, Long>) {
        val t = now()
        for ((k, until) in map) {
            if (until > t) {
                val s = states.getOrPut(k) { State() }
                synchronized(s) {
                    s.until = until
                    s.consecutiveFailures = 1
                }
            }
        }
    }
}