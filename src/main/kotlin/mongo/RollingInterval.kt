package io.github.andyrub18.mongo

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** How often a new collection starts, and the date suffix that names it (`app_logs_202610` for Month). */
internal enum class RollingInterval(pattern: String) {
    Year("uuuu"),
    Month("uuuuMM"),
    Day("uuuuMMdd"),
    Hour("uuuuMMddHH"),
    Minute("uuuuMMddHHmm");

    // Formatters are immutable and safe to share between threads
    private val suffix: DateTimeFormatter = DateTimeFormatter.ofPattern(pattern)

    companion object {
        fun getCollectionName(
            collectionName: String,
            interval: RollingInterval,
            timeZone: ZoneId = ZoneOffset.UTC,
            now: Instant = Instant.now()
        ): String = "${collectionName}_${interval.suffix.format(now.atZone(timeZone))}"
    }
}
