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
}
