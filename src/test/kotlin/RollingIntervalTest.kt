package io.github.andyrub18

import io.github.andyrub18.mongo.RollingInterval
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class RollingIntervalTest {

    // 02:00 UTC on October 3 is still the evening of October 2 in Port-au-Prince
    private val lateEveningInHaiti = Instant.parse("2026-10-03T02:00:00Z")

    @Test
    fun `collection names follow the configured time zone`() {
        assertEquals(
            "logs_20261003",
            RollingInterval.getCollectionName("logs", RollingInterval.Day, TimeZone.UTC, lateEveningInHaiti)
        )
        assertEquals(
            "logs_20261002",
            RollingInterval.getCollectionName(
                "logs", RollingInterval.Day, TimeZone.of("America/Port-au-Prince"), lateEveningInHaiti
            )
        )
    }

    @Test
    fun `every interval names collections with zero-padded date digits`() {
        val instant = Instant.parse("2026-01-02T03:04:05Z")
        // Kathmandu is UTC+5:45, so the minutes differ from UTC's too: 08:49 local
        val kathmandu = TimeZone.of("Asia/Kathmandu")

        val names = RollingInterval.entries.map { interval ->
            RollingInterval.getCollectionName("logs", interval, TimeZone.UTC, instant) to
                    RollingInterval.getCollectionName("logs", interval, kathmandu, instant)
        }

        assertEquals(
            listOf(
                "logs_2026" to "logs_2026",
                "logs_202601" to "logs_202601",
                "logs_20260102" to "logs_20260102",
                "logs_2026010203" to "logs_2026010208",
                "logs_202601020304" to "logs_202601020849",
            ),
            names
        )
    }
}
