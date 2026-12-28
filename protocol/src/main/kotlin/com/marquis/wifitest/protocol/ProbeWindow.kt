package com.marquis.wifitest.protocol

/**
 * Book-keeping of pings that are sent every interval but may be answered later than the next one is sent. A probe is
 * lost only when no reply came within [timeoutMs]; a slow reply is a slow reply. Probes are returned in send order.
 */
class ProbeWindow(private val timeoutMs: Int) {
    private class P(val seq: Int, val t: Long, val n: Long, var rtt: Float? = null, var done: Boolean = false)
    private val open = ArrayDeque<P>()

    /** [t] wall clock (ms) and [n] nanoTime of the request; [ok] = false when it could not be sent (counts as lost). */
    fun sent(seq: Int, t: Long, n: Long, ok: Boolean = true) { open.addLast(P(seq, t, n, done = !ok)) }

    fun reply(seq: Int, n: Long) {
        val p = open.firstOrNull { it.seq == seq && !it.done } ?: return
        val ms = (n - p.n) / 1_000_000f
        p.done = true
        if (ms <= timeoutMs) p.rtt = ms
    }

    /** Probes that are finished (answered or timed out) at [n]. */
    fun drain(n: Long): List<UxProbe> {
        val out = ArrayList<UxProbe>()
        while (true) {
            val p = open.firstOrNull() ?: break
            if (!p.done && n - p.n < timeoutMs * 1_000_000L) break
            open.removeFirst()
            out += UxProbe(p.t, p.rtt)
        }
        return out
    }
}
