package io.github.andyrub18

import io.github.andyrub18.mongo.BATCH_SIZE
import io.github.andyrub18.mongo.DEFAULT_COLLECTION_NAME
import io.github.andyrub18.mongo.FLUSH_INTERVAL_MS
import io.github.andyrub18.mongo.INCLUDE_LOCATION
import io.github.andyrub18.mongo.MAX_QUEUE_SIZE
import io.github.andyrub18.mongo.ROLLING_INTERVAL
import io.github.andyrub18.mongo.RollingInterval
import io.github.andyrub18.mongo.SERIALIZE_OBJECTS
import io.github.andyrub18.mongo.SHUTDOWN_TIMEOUT_MS
import io.github.andyrub18.mongo.TIME_ZONE
import io.github.andyrub18.mongo.WRITE_CONCERN
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

// Nothing listens on port 1. Server selection gives up quickly, so stopping the appender stays fast.
private const val UNREACHABLE_MONGO = "mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=200&connectTimeoutMS=200"

// Same unreachable server, but the worker stays blocked in server selection far longer than any test runs,
// so nothing ever drains the queue.
private const val STALLED_MONGO = "mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=30000&connectTimeoutMS=200"

/** Tests that need no MongoDB server. */
class MongoDbAppenderTest {

    @Test
    fun `attributes missing from the configuration fall back to the declared defaults`() {
        val ctx = startLoggerContext(
            mongoConfiguration(mapOf("connectionString" to UNREACHABLE_MONGO, "database" to "test"))
        )
        try {
            val appender = assertNotNull(ctx.mongoAppender(), "appender should be created from required attributes only")
            assertEquals(DEFAULT_COLLECTION_NAME, appender.baseCollectionName)
            assertEquals(RollingInterval.valueOf(ROLLING_INTERVAL), appender.rollingInterval)
            assertEquals(BATCH_SIZE, appender.batchSize)
            assertEquals(FLUSH_INTERVAL_MS, appender.flushIntervalMs)
            assertEquals(MAX_QUEUE_SIZE, appender.maxQueueSize)
            assertEquals(WRITE_CONCERN, appender.writeConcernStr)
            assertEquals(SHUTDOWN_TIMEOUT_MS, appender.shutdownTimeoutMs)
            assertEquals(TimeZone.of(TIME_ZONE), appender.timeZone)
            assertEquals(SERIALIZE_OBJECTS, appender.serializeObjects)
            assertEquals(emptyList(), appender.excludeFields)
            assertEquals(INCLUDE_LOCATION, appender.includeLocation)
            assertEquals(emptyList(), appender.indexedFields)
        } finally {
            ctx.stop()
        }
    }

    @Test
    fun `attributes present in the configuration override the defaults`() {
        val ctx = startLoggerContext(
            mongoConfiguration(
                mapOf(
                    "connectionString" to UNREACHABLE_MONGO,
                    "database" to "test",
                    "collection" to "app_logs",
                    "rollingInterval" to "Hour",
                    "batchSize" to 50,
                    "flushIntervalMs" to 250,
                    "maxQueueSize" to 1000,
                    "writeConcern" to "MAJORITY",
                    "shutdownTimeoutMs" to 1500,
                    "timeZone" to "America/Port-au-Prince",
                    "serializeObjects" to false,
                    "excludeFields" to " password , *token ",
                    "includeLocation" to true,
                    "indexedFields" to "level, properties.args.customer.name",
                )
            )
        )
        try {
            val appender = assertNotNull(ctx.mongoAppender())
            assertEquals("app_logs", appender.baseCollectionName)
            assertEquals(RollingInterval.Hour, appender.rollingInterval)
            assertEquals(50, appender.batchSize)
            assertEquals(250L, appender.flushIntervalMs)
            assertEquals(1000, appender.maxQueueSize)
            assertEquals("MAJORITY", appender.writeConcernStr)
            assertEquals(1500L, appender.shutdownTimeoutMs)
            assertEquals(TimeZone.of("America/Port-au-Prince"), appender.timeZone)
            assertEquals(false, appender.serializeObjects)
            assertEquals(listOf("password", "*token"), appender.excludeFields)
            assertEquals(true, appender.includeLocation)
            assertEquals(listOf("level", "properties.args.customer.name"), appender.indexedFields)
        } finally {
            ctx.stop()
        }
    }

    @Test
    fun `an unknown timeZone falls back to UTC instead of losing the appender`() {
        val ctx = startLoggerContext(
            mongoConfiguration(
                mapOf("connectionString" to UNREACHABLE_MONGO, "database" to "test", "timeZone" to "Mars/Olympus_Mons")
            )
        )
        try {
            assertEquals(TimeZone.UTC, assertNotNull(ctx.mongoAppender()).timeZone)
        } finally {
            ctx.stop()
        }
    }

    @Test
    fun `a configuration without a connectionString creates no appender`() {
        val ctx = startLoggerContext(mongoConfiguration(mapOf("database" to "test")))
        try {
            assertNull(ctx.mongoAppender())
        } finally {
            ctx.stop()
        }
    }

    @Test
    fun `events evicted by queue overflow are counted as dropped`() {
        val queueSize = 256
        val overflow = 100
        val appender = assertNotNull(
            MongoDbAppender.newBuilder()
                .setName("overflow")
                .setConnectionString(STALLED_MONGO)
                .setDatabase("test")
                .setMaxQueueSize(queueSize)
                .setShutdownTimeoutMs(300)
                .build()
        )
        appender.start()
        try {
            repeat(queueSize + overflow) { appender.append(logEvent("event $it")) }
            assertEquals(overflow.toLong(), appender.droppedEventCount)
        } finally {
            appender.stop()
        }
        // Mongo never answered, so stop() gave up after its timeout and discarded the full queue:
        // every event sent is accounted for as dropped.
        assertEquals((queueSize + overflow).toLong(), appender.droppedEventCount)
    }
}
