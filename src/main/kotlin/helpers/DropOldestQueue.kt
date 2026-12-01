package io.github.andyrub18.helpers

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The buffer between the logging threads and the appender's worker: bounded, and when full the oldest item
 * makes room for the newest. [offer] never waits for space or for MongoDB; it takes a lock only long enough
 * to move a reference or two. Measured faster than a kotlinx Channel and than a lock-free linked queue, with
 * one producer and with eight.
 *
 * @param onEvicted told about each item pushed out to make room, outside the lock
 */
internal class DropOldestQueue<T : Any>(private val capacity: Int, private val onEvicted: (T) -> Unit) {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val items = ArrayDeque<T>(capacity)
    private var closed = false

    /** Adds [item], evicting the oldest item if the queue is full. Returns false, adding nothing, once closed. */
    fun offer(item: T): Boolean {
        var evicted: T? = null
        lock.withLock {
            if (closed) return false
            if (items.size == capacity) evicted = items.removeFirst()
            items.addLast(item)
            notEmpty.signal()
        }
        evicted?.let(onEvicted)
        return true
    }

    /**
     * Moves up to [max] items into [into]. If there are none, waits up to [timeoutNanos] for one to arrive,
     * unless the queue is closed. Throws InterruptedException if the waiting thread is interrupted.
     */
    fun drainTo(into: MutableList<T>, max: Int, timeoutNanos: Long) {
        lock.withLock {
            var nanos = timeoutNanos
            while (items.isEmpty() && !closed && nanos > 0) nanos = notEmpty.awaitNanos(nanos)
            repeat(minOf(max, items.size)) { into.add(items.removeFirst()) }
        }
    }

    /** Refuses further items and wakes a thread waiting in [drainTo]. Items already queued stay to be drained. */
    fun close() {
        lock.withLock {
            closed = true
            notEmpty.signalAll()
        }
    }

    /** Closed, and nothing left to drain. */
    val isDrained: Boolean get() = lock.withLock { closed && items.isEmpty() }

    /** Removes everything still queued and returns how many items that was. */
    fun clear(): Int = lock.withLock { items.size.also { items.clear() } }
}
