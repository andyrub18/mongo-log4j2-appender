package io.github.andyruban.mongo

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format
import kotlinx.datetime.format.DateTimeFormat
import kotlinx.datetime.format.Padding
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant

internal enum class RollingInterval(val format: DateTimeFormat<LocalDateTime>) {
    Year(LocalDateTime.Format {
        year()
    }),
    Month(LocalDateTime.Format {
        year()
        monthNumber(Padding.ZERO)
    }),
    Day(LocalDateTime.Format {
        year()
        monthNumber(Padding.ZERO)
        day(Padding.ZERO)
    }),
    Hour(LocalDateTime.Format {
        year()
        monthNumber(Padding.ZERO)
        day(Padding.ZERO)
        hour(Padding.ZERO)
    }),
    Minute(LocalDateTime.Format {
        year()
        monthNumber(Padding.ZERO)
        day(Padding.ZERO)
        hour(Padding.ZERO)
        minute(Padding.ZERO)
    });

    companion object {
        fun getCollectionName(
            collectionName: String,
            interval: RollingInterval,
            timeZone: TimeZone = TimeZone.UTC,
            now: Instant = Clock.System.now()
        ): String {
            val local = now.toLocalDateTime(timeZone)
            return "${collectionName}_${local.format(interval.format)}"
        }
    }
}