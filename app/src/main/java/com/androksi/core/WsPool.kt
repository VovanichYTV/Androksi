package com.androksi.core

import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Warm pool of pre-connected WebSocket sessions per (DC, media flag).
 *
 * Telegram opens several connections per session; dialing TCP+TLS+WS for each
 * adds latency. The pool keeps a few ready connections in the background (refill
 * on miss and warmup at startup) so a client connection can borrow one instantly.
 *
 * Locking rules (ANR fix, 2026-12-12): network I/O must NEVER happen while
 * holding a queue lock. On blocked/black-holed mobile networks a dial can hang
 * for tens of seconds; the previous design dialed inside `synchronized(q)`,
 * which blocked the main thread (stop/restart → closeAll) and produced ANRs.
 * Now the queue lock is only held for microseconds (capacity check, add, take),
 * and sockets are closed outside it.
 *
 * Borrowed sockets carry no session state — the relay init is sent by the caller
 * after borrowing, so a stale pooled socket only ever fails at the first send and
 * the caller falls back to a fresh dial. Sockets are NOT recycled after a session:
 * the bridge closes them on teardown, exactly like the reference implementation's
 * pool consumers.
 */
class WsPool(
    private val log: ProxyLog,
    private val maxIdle: Int = MAX_IDLE,
    private val dial: (dc: Int, isMedia: Boolean, domain: String, path: String) -> RawWebSocket?,
) {

    companion object {
        const val MAX_IDLE = 4
        const val MAX_AGE_MS = 12_000L
    }

    private class Slot(val ws: RawWebSocket, val created: Long)

    private val queues = ConcurrentHashMap<String, ArrayDeque<Slot>>()
    private val refilling = ConcurrentHashMap<String, AtomicBoolean>()

    @Volatile
    private var closed = false

    private fun key(dc: Int, isMedia: Boolean) = "$dc:$isMedia"

    /** Take a ready connection; null when empty or all stale (refill scheduled). */
    fun borrow(dc: Int, isMedia: Boolean): RawWebSocket? {
        val k = key(dc, isMedia)
        val q = queues[k]
        if (q == null) {
            scheduleRefill(k, dc, isMedia)
            return null
        }
        var result: RawWebSocket? = null
        val stale = ArrayList<RawWebSocket>(1)
        synchronized(q) {
            while (!q.isEmpty()) {
                val slot = q.pollFirst()!!
                val age = System.nanoTime() / 1_000_000L - slot.created
                if (age > MAX_AGE_MS || slot.ws.closed) {
                    stale.add(slot.ws)
                    continue
                }
                result = slot.ws
                break
            }
        }
        for (s in stale) quietlyClose(s)
        scheduleRefill(k, dc, isMedia)
        return result
    }

    /**
     * Discard every warm connection of a DC. When a route stalls, the pooled
     * connections of that DC are suspect as well (same dead path): letting
     * sessions keep borrowing from them would repeat the stall on every new
     * connection and walk the whole failover chain each time.
     */
    fun drain(dc: Int, isMedia: Boolean) {
        val k = key(dc, isMedia)
        val q = queues.remove(k) ?: return
        val stale = ArrayList<RawWebSocket>(q.size)
        synchronized(q) {
            while (q.isNotEmpty()) stale.add(q.pollFirst()!!.ws)
        }
        for (s in stale) quietlyClose(s)
    }

    fun scheduleRefill(k: String, dc: Int, isMedia: Boolean) {
        if (closed) return
        val flag = refilling.getOrPut(k) { AtomicBoolean(false) }
        if (!flag.compareAndSet(false, true)) return
        val t = Thread({
            var made = 0
            try {
                val domains = DcTable.wsDomains(dc, isMedia)
                val path = DcTable.WS_PATH
                while (made < maxIdle && !closed) {
                    val q = queues.getOrPut(k) { ArrayDeque() }
                    // Drop stale entries and check capacity under a brief lock.
                    val stale = ArrayList<RawWebSocket>(1)
                    val hasRoom = synchronized(q) {
                        val now = System.nanoTime() / 1_000_000L
                        val it = q.iterator()
                        while (it.hasNext()) {
                            val s = it.next()
                            if (now - s.created > MAX_AGE_MS || s.ws.closed) {
                                it.remove()
                                stale.add(s.ws)
                            }
                        }
                        q.size < maxIdle
                    }
                    for (s in stale) quietlyClose(s)
                    if (!hasRoom) break

                    // DIAL OUTSIDE THE LOCK — may hang for tens of seconds on
                    // blocked mobile networks; must never block queue users.
                    var ws: RawWebSocket? = null
                    for (d in domains) {
                        if (closed) break
                        ws = dial(dc, isMedia, d, path)
                        if (ws != null) break
                    }
                    if (ws == null) break

                    // Add the result under a brief lock (re-check conditions).
                    var added = false
                    synchronized(q) {
                        if (!closed && queues[k] === q && q.size < maxIdle) {
                            q.addLast(Slot(ws, System.nanoTime() / 1_000_000L))
                            added = true
                        }
                    }
                    if (added) made++ else quietlyClose(ws)
                }
                if (made > 0) {
                    log.d("Пул: DC$dc${if (isMedia) " media" else ""} готово WS: $made")
                }
            } catch (e: Exception) {
                log.d("Пул: наполнение DC$dc не удалось: ${e.message}")
            } finally {
                flag.set(false)
            }
        }, "androksi-pool")
        t.isDaemon = true
        t.start()
    }

    /** Warm the most common DCs right after startup. */
    fun warmup() {
        if (closed) return
        for (dc in intArrayOf(2, 4)) {
            for (media in booleanArrayOf(false, true)) {
                scheduleRefill(key(dc, media), dc, media)
            }
        }
    }

    /**
     * Close the pool. Takes a snapshot and closes sockets OUTSIDE the queue
     * locks so a stuck refill thread can never block the caller.
     */
    fun closeAll() {
        closed = true
        val snapshot = HashMap(queues)
        queues.clear()
        refilling.clear()
        for ((_, q) in snapshot) {
            val items = synchronized(q) {
                val c = ArrayList(q)
                q.clear()
                c
            }
            for (s in items) quietlyClose(s.ws)
        }
    }

    private fun quietlyClose(ws: RawWebSocket) {
        try {
            ws.close()
        } catch (_: Exception) {
        }
    }
}