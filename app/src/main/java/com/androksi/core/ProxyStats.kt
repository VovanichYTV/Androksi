package com.androksi.core

import java.util.concurrent.atomic.AtomicLong

/** Counters shown in the UI / notification. */
class ProxyStats {
    val connectionsTotal = AtomicLong(0)
    val connectionsActive = AtomicLong(0)
    val connectionsWs = AtomicLong(0)
    val connectionsCf = AtomicLong(0)
    val connectionsWorker = AtomicLong(0)
    val connectionsTcp = AtomicLong(0)
    val responding = AtomicLong()
    val respondingMedia = AtomicLong()
    val routeFailures = AtomicLong()
    @Volatile var lastRoute = ""
    @Volatile var lastReplyMs = -1L
    val connectionsBad = AtomicLong(0)
    val wsErrors = AtomicLong(0)
    val bytesUp = AtomicLong(0)
    val bytesDown = AtomicLong(0)
    val poolHits = AtomicLong(0)
    val poolMisses = AtomicLong(0)

    fun reset() {
        listOf(
            connectionsTotal, connectionsWs, connectionsCf, connectionsTcp,
            connectionsBad, wsErrors, bytesUp, bytesDown,
        ).forEach { it.set(0) }
    }

    fun summaryRu(): String {
        val parts = mutableListOf("акт:${connectionsActive.get()}")
        val ws = connectionsWs.get()
        if (ws > 0) parts.add("ws:$ws")
        val cf = connectionsCf.get()
        if (cf > 0) parts.add("cf:$cf")
        val wk = connectionsWorker.get()
        if (wk > 0) parts.add("wk:$wk")
        val tcp = connectionsTcp.get()
        if (tcp > 0) parts.add("tcp:$tcp")
        val err = wsErrors.get()
        if (err > 0) parts.add("ош:$err")
        parts.add("↑${humanBytes(bytesUp.get())} ↓${humanBytes(bytesDown.get())}")
        return parts.joinToString(" | ")
    }

    companion object {
        fun humanBytes(n: Long): String {
            var f = n.toDouble()
            val units = arrayOf("Б", "КБ", "МБ", "ГБ", "ТБ")
            var i = 0
            while (f >= 1024 && i < units.size - 1) {
                f /= 1024
                i++
            }
            return if (i == 0) "${n}Б" else String.format(java.util.Locale.US, "%.1f%s", f, units[i])
        }
    }
}

/** One log line. */
data class LogEntry(val timeMs: Long, val level: String, val message: String)

/**
 * In-memory log ring with an optional listener (UI / notification).
 * Thread-safe.
 */
class ProxyLog(private val maxEntries: Int = 100_000) {

    @Volatile var verbose: Boolean = false

    /** In-memory size cap (bytes); the user-facing "max log MB" setting. */
    @Volatile var maxBytes: Long = 5L * 1024 * 1024

    private val entries = ArrayDeque<LogEntry>()
    private val lock = Any()
    private var totalBytes = 0L

    @Volatile
    var listener: ((LogEntry) -> Unit)? = null

    fun i(message: String) = add("I", message)
    fun w(message: String) = add("W", message)
    fun e(message: String) = add("E", message)
    fun d(message: String) { if (verbose) add("D", message) }

    private fun add(level: String, message: String) {
        val entry = LogEntry(System.currentTimeMillis(), level, message)
        val sz = entry.message.length + 48
        synchronized(lock) {
            entries.addLast(entry)
            totalBytes += sz
            while (entries.size > maxEntries || totalBytes > maxBytes) {
                val old = entries.removeFirst()
                totalBytes -= (old.message.length + 48)
            }
        }
        listener?.invoke(entry)
    }

    fun snapshot(): List<LogEntry> = synchronized(lock) { entries.toList() }

    fun clear() = synchronized(lock) {
        entries.clear()
        totalBytes = 0L
    }
}