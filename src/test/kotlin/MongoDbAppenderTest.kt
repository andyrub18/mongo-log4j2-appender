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
import org.apache.logging.log4j.Level
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
            val appender =
                assertNotNull(ctx.mongoAppender(), "appender should be created from required attributes only")
            assertEquals(DEFAULT_COLLECTION_NAME, appender.baseCollectionName)
            assertEquals(RollingInterval.valueOf(ROLLING_INTERVAL), appender.rollingInterval)
            assertEquals(BATCH_SIZE, appender.batchSize)
            assertEquals(FLUSH_INTERVAL_MS, appender.flushIntervalMs)
            assertEquals(MAX_QUEUE_SIZE, appender.maxQueueSize)
            assertEquals(WRITE_CONCERN, appender.writeConcernStr)
            assertEquals(SHUTDOWN_TIMEOUT_MS, appender.shutdownTimeoutMs)
            assertEquals(ZoneId.of(TIME_ZONE), appender.timeZone)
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
            assertEquals(ZoneId.of("America/Port-au-Prince"), appender.timeZone)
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
            assertEquals(ZoneOffset.UTC, assertNotNull(ctx.mongoAppender()).timeZone)
        } finally {
            ctx.stop()
        }
    }

    /** A builder with the required attributes; build() never connects. */
    private fun configured(): MongoDbAppender.Builder =
        MongoDbAppender.newBuilder().setName("cfg").setConnectionString(UNREACHABLE_MONGO).setDatabase("test")

    @Test
    fun `an unknown rollingInterval falls back to Day and is reported`() {
        val status = captureStatus {
            val appender = assertNotNull(configured().setRollingInterval("Fortnight").build())
            assertEquals(RollingInterval.Day, appender.rollingInterval)
        }

        val report = status.single { "rollingInterval" in it.text }
        assertEquals(Level.ERROR, report.level)
        assertEquals("MongoDbAppender cfg: unknown rollingInterval 'Fortnight', using Day", report.text)
    }

    @Test
    fun `rollingInterval is read in any letter case`() {
        val appender = assertNotNull(configured().setRollingInterval("month").build())
        assertEquals(RollingInterval.Month, appender.rollingInterval)
    }

    @Test
    fun `an unknown writeConcern falls back to W1 and is reported`() {
        val status = captureStatus { assertNotNull(configured().setWriteConcern("W5").build()) }

        val report = status.single { "writeConcern" in it.text }
        assertEquals(Level.ERROR, report.level)
        assertEquals("MongoDbAppender cfg: unknown writeConcern 'W5', using W1", report.text)
    }

    @Test
    fun `minute rolling is reported as a warning`() {
        val status = captureStatus { assertNotNull(configured().setRollingInterval("Minute").build()) }

        val report = status.single { "Minute" in it.text }
        assertEquals(Level.WARN, report.level)
        assertTrue("1,440 collections a day" in report.text, report.text)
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
    fun `a malformed connectionString creates no appender, and the error leaves the string out`() {
        // The port is not a number. The password must not reach the status log.
        val malformed = "mongodb://alice:s3cret@db.example.com:notaport/"

        val status = captureStatus {
            val ctx =
                startLoggerContext(mongoConfiguration(mapOf("connectionString" to malformed, "database" to "test")))
            try {
                assertNull(ctx.mongoAppender())
            } finally {
                ctx.stop()
            }
        }

        val report = status.single { it.text.startsWith("MongoDbAppender $APPENDER_NAME: invalid connectionString") }
        assertEquals(Level.ERROR, report.level)
        assertFalse(status.any { "s3cret" in it.text }, "the password reached the status log")
    }

    @Test
    fun `checking a mongodb+srv connectionString does no DNS lookup`() {
        // Parsing a mongodb+srv:// string normally looks up the host's TXT record. Doing that while Log4j
        // reads its configuration would put network I/O, and DNS failures that lose the appender, there;
        // the lookup belongs to start(), where a failure is counted and reported.
        val host = "cluster0.build-check.example"

        val appender = MongoDbAppender.newBuilder()
            .setName("srv")
            .setConnectionString("mongodb+srv://$host/")
            .setDatabase("test")
            .build()

        assertNotNull(appender)
        assertFalse(RecordingDnsClientProvider.queried.any { host in it }, "build() looked up $host")
    }

    @Test
    fun `events that arrive after a failed start are counted as dropped and reported once`() {
        // Built directly, past the builder's checks, so start() itself fails, as it would for any
        // problem the builder can't foresee
        val appender = MongoDbAppender(
            name = "broken", filter = null, connectionString = "not a connection string", databaseName = "test",
            baseCollectionName = "logs", rollingInterval = RollingInterval.Day, batchSize = 10,
            flushIntervalMs = 1_000, maxQueueSize = 256, writeConcernStr = "W1"
        )

        val status = captureStatus {
            appender.start()
            repeat(5) { appender.append(logEvent("event $it")) }
            appender.stop()
        }

        assertEquals(5, appender.droppedEventCount)
        val notRunning = status.filter { it.text.startsWith("MongoDbAppender broken is not running") }
        assertEquals(1, notRunning.size, "expected one report, not one per event")
        assertEquals(Level.ERROR, notRunning.single().level)
    }

    @Test
    fun `an event that arrives after stop is counted as dropped`() {
        val appender = assertNotNull(configured().setShutdownTimeoutMs(300).build())
        appender.start()
        appender.stop()
        val before = appender.droppedEventCount

        appender.append(logEvent("too late"))

        assertEquals(before + 1, appender.droppedEventCount)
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
        val status = captureStatus {
            appender.start()
            try {
                repeat(queueSize + overflow) { appender.append(logEvent("event $it")) }
                assertEquals(overflow.toLong(), appender.droppedEventCount)
            } finally {
                appender.stop()
            }
        }
        // Mongo never answered, so stop() gave up after its timeout and discarded the full queue:
        // every event sent is accounted for as dropped.
        assertEquals((queueSize + overflow).toLong(), appender.droppedEventCount)
        // The worker was stuck the whole time, so it reported the overflow as it ended, with the exact count
        val report = status.single { "queue was full" in it.text }
        assertEquals(Level.ERROR, report.level)
        assertTrue(report.text.startsWith("MongoDbAppender overflow dropped $overflow events"), report.text)
    }

    @Test
    fun `queue overflow is reported while it happens, not only at shutdown`() {
        val queueSize = 256
        // UNREACHABLE_MONGO: each attempt to reach the server takes 200 ms, so the worker takes at most a
        // batch or two while these events go in, and most of them overflow the queue
        val appender =
            assertNotNull(configured().setName("burst").setMaxQueueSize(queueSize).setShutdownTimeoutMs(300).build())

        watchStatus { received ->
            appender.start()
            try {
                repeat(queueSize * 8) { appender.append(logEvent("event $it")) }

                val report = awaitStatus(received, Duration.ofSeconds(10)) { "queue was full" in it.text }

                assertNotNull(report, "no overflow report while the appender was running")
                assertEquals(Level.ERROR, report.level)
                assertTrue(
                    Regex(
                        "MongoDbAppender burst dropped [1-9][0-9]* events, oldest first, " +
                            "because its queue was full \\(maxQueueSize 256\\).*"
                    ).matches(report.text),
                    report.text
                )
            } finally {
                appender.stop()
            }
        }
    }
}
