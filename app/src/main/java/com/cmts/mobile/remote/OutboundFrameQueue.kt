package com.cmts.mobile.remote

/** Bounded queues with control priority; sleeps until a producer enqueues or the socket closes. */
internal class OutboundFrameQueue(private val controlLimit: Int = 64, private val sampleLimit: Int = 8) {
    private val monitor = Object()
    private val control = ArrayDeque<ByteArray>()
    private val samples = ArrayDeque<ByteArray>()
    // ByteArray uses reference identity; each WebSocket frame is newly encoded.
    private val boundaries = mutableSetOf<ByteArray>()
    private var closed = false

    fun control(bytes: ByteArray, replaceOldest: Boolean = true) = synchronized(monitor) {
        if (closed) return@synchronized
        if (control.size == controlLimit) {
            if (!replaceOldest) return@synchronized
            control.removeFirst()
        }
        control.addLast(bytes)
        monitor.notifyAll()
    }

    fun sample(bytes: ByteArray, boundary: Boolean = false) = synchronized(monitor) {
        if (closed) return@synchronized
        if (samples.size == sampleLimit) {
            // Preserve FIFO order. Skipping an unsent loss but keeping recovery
            // would let a slow client integrate across the missing interval.
            val ordinary = samples.indexOfFirst { it !in boundaries }
            if (ordinary >= 0) samples.removeAt(ordinary)
            else if (sampleLimit == 1 && !boundary) return@synchronized
            else boundaries.remove(samples.removeFirst()) // only losses remain
        }
        samples.addLast(bytes)
        if (boundary) boundaries.add(bytes)
        monitor.notifyAll()
    }

    fun take(): ByteArray? = synchronized(monitor) {
        while (!closed && control.isEmpty() && samples.isEmpty()) monitor.wait()
        if (closed) null else if (control.isNotEmpty()) control.removeFirst() else samples.removeFirst().also { boundaries.remove(it) }
    }

    fun close() = synchronized(monitor) {
        closed = true
        control.clear()
        samples.clear()
        boundaries.clear()
        monitor.notifyAll()
    }
}
