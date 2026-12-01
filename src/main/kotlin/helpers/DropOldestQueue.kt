package io.github.andyrub18.helpers

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/**
 * The buffer between the logging threads and the appender's worker: bounded, and when full the oldest item
 * makes room for the newest. [offer] never waits and takes no lock, so neither a slow MongoDB nor other
 * logging threads hold up a logging thread. Many threads may offer; one thread (the worker) drains.
 *
 * Lock-free on purpose. A single lock around an array was faster on average, but with 16 threads logging
 * flat out about 1 offer in 100 waited ~160 µs for it; this queue keeps that p99 near 20 µs.
 *
 * @param onEvicted told about each item pushed out to make room
 */
internal class DropOldestQueue<T : Any>(private val capacity: Int, private val onEvicted: (T) -> Unit) {
    private val items = ConcurrentLinkedQueue<T>()

    // Kept next to items rather than asked of it: ConcurrentLinkedQueue.size() walks the whole queue. It can
    // briefly run ahead of or behind the items, so the bound can be overshot by a few in-flight offers.
    private val size = AtomicInteger()

    @Volatile
    private var closed = false

    // The draining thread while it is parked in drainTo, so an offer or close knows to wake it
    @Volatile
    private var waiter: Thread? = null

    /** Adds [item], evicting the oldest item if the queue is full. Returns false, adding nothing, once closed. */
    fun offer(item: T): Boolean {
        if (closed) return false
        items.offer(item)
        if (size.incrementAndGet() > capacity) {
            items.poll()?.let { oldest ->
                size.decrementAndGet()
                onEvicted(oldest)
            }
        }
        // close() ran while this offer was in flight. If the item is still here, take it back: the caller
        // counts it. If it's gone, the drain or clear() that took it accounts for it.
        if (closed && items.remove(item)) {
            size.decrementAndGet()
            return false
        }
        waiter?.let(LockSupport::unpark)
        return true
    }

    /**
     * Moves up to [max] items into [into]. If there are none, waits up to [timeoutNanos] for one to arrive,
     * unless the queue is closed. Called by one thread at a time. Throws InterruptedException if that thread
     * is interrupted while waiting.
     */
    fun drainTo(into: MutableList<T>, max: Int, timeoutNanos: Long) {
        if (max <= 0 || take(into, max) > 0 || closed || timeoutNanos <= 0) return
        val deadline = System.nanoTime() + timeoutNanos
        waiter = Thread.currentThread()
        try {
            while (true) {
                // Checked after publishing [waiter], so an item offered meanwhile is either seen here or wakes us
                if (take(into, max) > 0 || closed) return
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return
                LockSupport.parkNanos(this, remaining)
                if (Thread.interrupted()) throw InterruptedException()
            }
        } finally {
            waiter = null
        }
    }

    private fun take(into: MutableList<T>, max: Int): Int {
        var taken = 0
        while (taken < max) {
            val item = items.poll() ?: break
            size.decrementAndGet()
            into.add(item)
            taken++
        }
        return taken
    }

    /** Refuses further items and wakes a thread waiting in [drainTo]. Items already queued stay to be drained. */
    fun close() {
        closed = true
        waiter?.let(LockSupport::unpark)
    }

    /** Closed, and nothing left to drain. */
    val isDrained: Boolean get() = closed && items.isEmpty()

    /** Removes everything still queued and returns how many items that was. */
    fun clear(): Int {
        var removed = 0
        while (items.poll() != null) {
            size.decrementAndGet()
            removed++
        }
        return removed
    }
}
