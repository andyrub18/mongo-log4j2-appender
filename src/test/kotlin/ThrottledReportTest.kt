package io.github.andyrub18

import io.github.andyrub18.helpers.ThrottledReport
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals

/** How a growing count, such as queue overflow, is turned into occasional reports. */
class ThrottledReportTest {
    private val reports = mutableListOf<Long>()
    private val throttle = ThrottledReport(Duration.ofMinutes(1)) { reports += it }

    private fun at(seconds: Long) = Duration.ofSeconds(seconds).toNanos()

    @Test
    fun `the first increase is reported at once`() {
        throttle.update(5, at(0))

        assertEquals(listOf(5L), reports)
    }

    @Test
    fun `nothing is reported while the count does not grow`() {
        throttle.update(0, at(0))
        throttle.update(5, at(1))
        throttle.update(5, at(120))

        assertEquals(listOf(5L), reports)
    }

    @Test
    fun `increases within an interval are held, then reported together`() {
        throttle.update(5, at(0))
        throttle.update(8, at(10))
        throttle.update(20, at(59))
        throttle.update(21, at(60))

        assertEquals(listOf(5L, 16L), reports)
    }

    @Test
    fun `after a quiet interval, a new increase is reported at once`() {
        throttle.update(5, at(0))
        throttle.update(7, at(600))

        assertEquals(listOf(5L, 2L), reports)
    }

    @Test
    fun `flush reports what is held, however recent the last report`() {
        throttle.update(5, at(0))
        throttle.update(9, at(1))
        throttle.flush(9, at(2))
        throttle.flush(9, at(3))

        assertEquals(listOf(5L, 4L), reports)
    }
}
