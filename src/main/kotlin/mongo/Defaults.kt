package io.github.andyruban.mongo

import kotlinx.datetime.TimeZone
const val DEFAULT_COLLECTION_NAME = "logs"
const val BATCH_SIZE = 500
const val ROLLING_INTERVAL = "Day"
const val FLUSH_INTERVAL_MS = 2_000L
const val MAX_QUEUE_SIZE = 8_192
const val WRITE_CONCERN = "W1"
const val SHUTDOWN_TIMEOUT_MS = 10_000L

val LocalTimezone = TimeZone.of("America/Port-au-Prince")