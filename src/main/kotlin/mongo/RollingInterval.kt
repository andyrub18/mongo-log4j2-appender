package io.github.andyruban.mongo

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.format
import kotlinx.datetime.format.DateTimeFormat
import kotlinx.datetime.format.Padding
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

enum class RollingInterval(val format: DateTimeFormat<LocalDateTime>) {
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
        fun getCollectionName(collectionName: String, interval: RollingInterval): String {
            val now = Clock.System.now().toLocalDateTime(LocalTimezone)
            return "${collectionName}_${now.format(interval.format)}"
        }
    }
}