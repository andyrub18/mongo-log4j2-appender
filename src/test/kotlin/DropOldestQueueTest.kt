package io.github.andyrub18

import io.github.andyrub18.helpers.DropOldestQueue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The buffer between logging threads and the worker. */
class DropOldestQueueTest {

    @Test
    fun `when full, the oldest item makes room and is reported`() {
        val evicted = mutableListOf<Int>()
        val queue = DropOldestQueue<Int>(3) { evicted += it }

        (1..5).forEach { assertTrue(queue.offer(it)) }

        val drained = mutableListOf<Int>()
        queue.drainTo(drained, 10, 0)
        assertEquals(listOf(3, 4, 5), drained)
        assertEquals(listOf(1, 2), evicted)
    }

    @Test
    fun `drainTo takes at most max items and leaves the rest`() {
        val queue = DropOldestQueue<Int>(10) {}
        (1..5).forEach { queue.offer(it) }

        val first = mutableListOf<Int>()
        queue.drainTo(first, 2, 0)
        val rest = mutableListOf<Int>()
        queue.drainTo(rest, 10, 0)

        assertEquals(listOf(1, 2), first)
        assertEquals(listOf(3, 4, 5), rest)
    }

    @Test
    fun `drainTo waits up to its timeout when the queue is empty`() {
        val queue = DropOldestQueue<Int>(10) {}

        val start = System.nanoTime()
        queue.drainTo(mutableListOf(), 10, TimeUnit.MILLISECONDS.toNanos(200))
        val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

        assertTrue(waitedMs >= 150, "returned after $waitedMs ms")
    }

    @Test
    fun `close wakes a waiting drainTo, and later offers are refused`() {
        val queue = DropOldestQueue<Int>(10) {}
        val waiting = CountDownLatch(1)
        var wokeAfterMs = -1L
        val consumer = thread {
            val start = System.nanoTime()
            waiting.countDown()
            queue.drainTo(mutableListOf(), 10, TimeUnit.SECONDS.toNanos(30))
            wokeAfterMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        }
        waiting.await()
        Thread.sleep(100)

        queue.close()
        consumer.join(5_000)

        assertFalse(consumer.isAlive)
        assertTrue(wokeAfterMs in 0..5_000, "woke after $wokeAfterMs ms")
        assertFalse(queue.offer(1))
        assertTrue(queue.isDrained)
    }

    @Test
    fun `items queued before close are still drained, and clear counts what is left`() {
        val queue = DropOldestQueue<Int>(10) {}
        (1..4).forEach { queue.offer(it) }
        queue.close()

        val drained = mutableListOf<Int>()
        queue.drainTo(drained, 1, TimeUnit.SECONDS.toNanos(30)) // closed: returns without waiting

        assertEquals(listOf(1), drained)
        assertFalse(queue.isDrained)
        assertEquals(3, queue.clear())
        assertTrue(queue.isDrained)
    }

    @Test
    fun `under concurrent offers every item is either drained or evicted, exactly once`() {
        val evicted = Collections.synchronizedList(mutableListOf<Int>())
        val queue = DropOldestQueue<Int>(64) { evicted += it }
        val producers = 8
        val perProducer = 20_000
        val drained = mutableListOf<Int>()
        val consumer = thread {
            while (!queue.isDrained) queue.drainTo(drained, 100, TimeUnit.MILLISECONDS.toNanos(10))
        }

        (0 until producers).map { p ->
            thread { repeat(perProducer) { queue.offer(p * perProducer + it) } }
        }.forEach { it.join() }
        queue.close()
        consumer.join(10_000)

        assertFalse(consumer.isAlive)
        val all = drained + evicted
        assertEquals(producers * perProducer, all.size)
        assertEquals(producers * perProducer, all.toSet().size)
    }
}
