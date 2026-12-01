package io.github.andyrub18.helpers

import java.time.Duration

/**
 * Turns a growing count, such as events dropped so far, into occasional reports rather than one per increase.
 * The first increase is reported at once; later ones at most once per [interval], each report giving how much
 * the count grew since the previous one. Not thread-safe: one thread calls it.
 *
 * @param report given how much the count grew since the last report
 */
internal class ThrottledReport(interval: Duration, private val report: (added: Long) -> Unit) {
    private val intervalNanos = interval.toNanos()
    private var reportedTotal = 0L
    private var lastReportNanos = 0L
    private var hasReported = false

    /** Reports the growth up to [total], unless the last report was less than an interval ago. */
    fun update(total: Long, nowNanos: Long) {
        if (total <= reportedTotal) return
        if (hasReported && nowNanos - lastReportNanos < intervalNanos) return
        flush(total, nowNanos)
    }

    /** Reports the growth up to [total], however recent the last report was. */
    fun flush(total: Long, nowNanos: Long) {
        if (total <= reportedTotal) return
        report(total - reportedTotal)
        reportedTotal = total
        lastReportNanos = nowNanos
        hasReported = true
    }
}
