package io.github.andyrub18

import com.mongodb.client.model.CreateCollectionOptions
import com.mongodb.client.model.Filters
import com.mongodb.client.model.ValidationOptions
import com.mongodb.kotlin.client.coroutine.MongoClient
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import io.github.andyrub18.mongo.LogEntry
import io.github.andyrub18.mongo.RollingInterval
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import org.apache.logging.log4j.Level
import org.bson.Document
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.mongodb.MongoDBContainer
import java.time.Instant
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val DATABASE = "appender_test"

// internal = public on the JVM, so the appender's reflective mapping can read them
internal data class Customer(val name: String, val password: String)
internal data class Order(val id: Int, val customer: Customer, val items: List<String>, val placedAt: Instant)

/** End-to-end tests against a real MongoDB; skipped when Docker is not available. */
@Testcontainers(disabledWithoutDocker = true)
class MongoDbAppenderContainerTest {

    companion object {
        // Single-node replica set, like a production deployment (Testcontainers 2 defaults to standalone)
        @Container
        @JvmField
        val mongo: MongoDBContainer = MongoDBContainer("mongo:8").withReplicaSet()
    }

    private fun attributes(collection: String) = mapOf(
        "connectionString" to mongo.connectionString,
        "database" to DATABASE,
        "collection" to collection,
        // Acknowledged writes, so the counts read back right after stop are final
        "writeConcern" to "ACKNOWLEDGED",
        // Nothing is written by batch size or timer during a test; only stop() flushes
        "batchSize" to 10_000,
        "flushIntervalMs" to 600_000,
    )

    @Test
    fun `events still buffered when the logger context stops are written to Mongo`() {
        val collection = uniqueCollection("flush_on_stop")
        val ctx = startLoggerContext(mongoConfiguration(attributes(collection)))
        val logger = ctx.getLogger("flush-on-stop")

        repeat(250) { logger.info("event {}", it) }
        assertEquals(0, countLogs(collection), "events should still be buffered before stop")

        ctx.stop()

        assertEquals(250, countLogs(collection))
        val doc = firstLog(collection)
        assertEquals("INFO", doc.getString("level"))
        assertTrue(doc.getString("renderedMessage").startsWith("event "))
    }

    @Test
    fun `reconfiguring stops the old appender and writes what it buffered`() {
        val collection = uniqueCollection("reconfigure")
        val ctx = startLoggerContext(mongoConfiguration(attributes(collection)))
        try {
            val oldAppender = assertNotNull(ctx.mongoAppender())
            repeat(40) { ctx.getLogger("reconfigure").info("before reload {}", it) }

            // What a monitorInterval reload or Configurator.reconfigure does
            ctx.setConfiguration(mongoConfiguration(attributes(collection)))

            assertTrue(oldAppender.isStopped)
            assertEquals(40, countLogs(collection))
        } finally {
            ctx.stop()
        }
    }

    @Test
    fun `events the server rejects are dropped once instead of retried into duplicates`() {
        val collection = uniqueCollection("rejected")
        // A validator that refuses some documents: a per-document failure that no retry can fix
        withDatabase { db ->
            db.createCollection(
                RollingInterval.getCollectionName(collection, RollingInterval.Year),
                CreateCollectionOptions().validationOptions(
                    ValidationOptions().validator(Filters.not(Filters.regex("renderedMessage", "^poison")))
                )
            )
        }
        val ctx = startLoggerContext(mongoConfiguration(attributes(collection) + ("rollingInterval" to "Year")))
        val appender = assertNotNull(ctx.mongoAppender())
        val logger = ctx.getLogger("rejected")

        repeat(10) { logger.info("event {}", it) }
        repeat(2) { logger.info("poison {}", it) }
        ctx.stop()

        assertEquals(10, countLogs(collection))
        assertEquals(2, appender.droppedEventCount)
    }

    @Test
    fun `a batch stored despite a write concern error is not written again`() {
        val collection = uniqueCollection("write_concern")
        // The container is a single-node replica set: w:2 can never be satisfied, but the primary
        // still stores the documents before reporting the write concern error
        val ctx = startLoggerContext(mongoConfiguration(attributes(collection) + ("writeConcern" to "W2")))
        val appender = assertNotNull(ctx.mongoAppender())

        repeat(30) { ctx.getLogger("write-concern").info("event {}", it) }
        ctx.stop()

        assertEquals(30, countLogs(collection))
        assertEquals(0, appender.droppedEventCount)
    }

    @Test
    fun `re-sending a batch the server already stored does not duplicate it`() {
        val collection = uniqueCollection("resend")
        val appender = assertNotNull(
            MongoDbAppender.newBuilder()
                .setName("resend")
                .setConnectionString(mongo.connectionString)
                .setDatabase(DATABASE)
                .build()
        )
        val entries = List(20) { LogEntry.fromLogEvent(logEvent("event $it")) }

        withDatabase { db ->
            val col = db.getCollection<LogEntry>(collection)
            appender.flushBatchResilient(col, entries)
            // What a retry does after a network error hid the first attempt's success
            appender.flushBatchResilient(col, entries)
        }

        val storedIds = withDatabase { db ->
            db.getCollection<Document>(collection).find().toList().map { it.getObjectId("_id") }
        }
        assertEquals(entries.map { it.id }.sorted(), storedIds.sorted())
        assertEquals(0, appender.droppedEventCount)
    }

    @Test
    fun `rolled collections are named in the configured time zone`() {
        val collection = uniqueCollection("zoned")
        // UTC+9 without daylight saving: with hourly rolling its names never match UTC's
        val tokyo = TimeZone.of("Asia/Tokyo")
        val before = RollingInterval.getCollectionName(collection, RollingInterval.Hour, tokyo)
        val ctx = startLoggerContext(
            mongoConfiguration(attributes(collection) + mapOf("rollingInterval" to "Hour", "timeZone" to "Asia/Tokyo"))
        )

        ctx.getLogger("zoned").info("hello")
        ctx.stop()
        val after = RollingInterval.getCollectionName(collection, RollingInterval.Hour, tokyo)

        // before/after: tolerate the test running across an hour boundary
        val created = withDatabase { db ->
            db.listCollectionNames().toList().filter { it.startsWith("${collection}_") }
        }
        assertTrue(created.isNotEmpty() && created.all { it in setOf(before, after) }, "got $created, expected $before")
        assertEquals(1, countLogs(collection))
    }

    @Test
    fun `each event goes to the collection of the period it was logged in`() {
        val collection = uniqueCollection("period")
        val ctx = startLoggerContext(
            mongoConfiguration(
                attributes(collection) + mapOf("rollingInterval" to "Day", "timeZone" to "America/Port-au-Prince")
            )
        )
        val appender = assertNotNull(ctx.mongoAppender())

        // Either side of midnight in Port-au-Prince (UTC-4 in October), weeks before the batch is written.
        // The batch is written now, in one go, so the clock at write time must not decide the collection.
        appender.append(logEventAt("2026-10-02T03:59:59.900Z", "Oct 1, 23:59:59.900 local"))
        appender.append(logEventAt("2026-10-02T04:00:00.100Z", "Oct 2, 00:00:00.100 local"))
        ctx.stop()

        val counts = withDatabase { db ->
            listOf("${collection}_20261001", "${collection}_20261002")
                .associateWith { db.getCollection<Document>(it).countDocuments() }
        }
        assertEquals(mapOf("${collection}_20261001" to 1L, "${collection}_20261002" to 1L), counts)
        assertEquals(2, countLogs(collection))
        assertEquals(0, appender.droppedEventCount)
    }

    @Test
    fun `the MongoDB driver's own events below WARN are not stored`() {
        val collection = uniqueCollection("driverlogs")
        val ctx = startLoggerContext(mongoConfiguration(attributes(collection)))
        val appender = assertNotNull(ctx.mongoAppender())

        // What the driver logs while this appender writes. Stored, each write would produce more of them.
        appender.append(logEvent("org.mongodb.driver.protocol.command", Level.DEBUG, "Command \"insert\" succeeded"))
        appender.append(logEvent("org.mongodb.driver.connection", Level.INFO, "Connection created"))
        appender.append(logEvent("org.mongodb.driver", Level.TRACE, "the driver's root logger"))
        // A driver warning is a real problem worth keeping, and an application's DEBUG events are its own
        appender.append(logEvent("org.mongodb.driver.cluster", Level.WARN, "Server selection is taking long"))
        appender.append(logEvent("com.example.orders", Level.DEBUG, "order 42 validated"))
        ctx.stop()

        val stored = withDatabase { db ->
            db.listCollectionNames().toList()
                .filter { it.startsWith("${collection}_") }
                .flatMap { db.getCollection<Document>(it).find().toList() }
                .map { it.getString("loggerName") }
        }
        assertEquals(setOf("org.mongodb.driver.cluster", "com.example.orders"), stored.toSet())
        assertEquals(2, stored.size)
        // Ignored, not lost
        assertEquals(0, appender.droppedEventCount)
    }

    @Test
    fun `logged objects are stored as nested documents that can be queried`() {
        val collection = uniqueCollection("nested")
        val ctx = startLoggerContext(mongoConfiguration(attributes(collection) + ("excludeFields" to "password")))
        val logger = ctx.getLogger("orders")

        val oct2 = Instant.parse("2026-10-02T10:00:00Z")
        val oct1 = Instant.parse("2026-10-01T10:00:00Z")
        logger.info("order placed {}", Order(42, Customer("alice", "s3cret"), listOf("A1", "B2"), oct2))
        logger.info("order placed {}", Order(43, Customer("bob", "hunter2"), listOf("C3"), oct1))
        ctx.stop()

        val (found, placedOnOct2) = withDatabase { db ->
            val name = db.listCollectionNames().toList().first { it.startsWith("${collection}_") }
            val logs = db.getCollection<Document>(name)
            logs.find(Filters.eq("properties.args.customer.name", "alice")).toList() to
                    // A date-range query on a java.time.Instant field: only works if it was stored as a BSON date
                    logs.find(Filters.gte("properties.args.placedAt", Date.from(Instant.parse("2026-10-02T00:00:00Z"))))
                        .toList()
        }
        // The single {} argument of "order placed {}"
        fun Document.loggedOrder() =
            get("properties", Document::class.java).getList("args", Document::class.java).single()

        assertEquals(1, found.size)
        assertEquals(listOf(42), placedOnOct2.map { it.loggedOrder().getInteger("id") })
        val order = found.single().loggedOrder()
        assertEquals(42, order.getInteger("id"))
        assertEquals(listOf("A1", "B2"), order.getList("items", String::class.java))
        assertEquals(setOf("name"), order.get("customer", Document::class.java).keys)
        // excludeFields covers the structured data. renderedMessage is Log4j's formatted text, built from
        // toString() exactly as a console or file appender prints it, so a data class's default toString()
        // still shows the password there; keeping it out of the text means overriding toString().
        assertFalse(found.single().get("properties", Document::class.java).toJson().contains("s3cret"))
    }

    @Test
    fun `logged Java beans are stored by their getters and can be queried`() {
        val collection = uniqueCollection("javabean")
        val ctx = startLoggerContext(mongoConfiguration(attributes(collection) + ("excludeFields" to "password")))
        val logger = ctx.getLogger("orders")

        val placedAt = Instant.parse("2026-10-02T10:00:00Z")
        logger.info("order placed {}", JavaOrder(42, JavaCustomer("alice", "s3cret"), listOf("A1"), placedAt, true))
        logger.info("order placed {}", JavaOrder(43, JavaCustomer("bob", "hunter2"), listOf("C3"), placedAt, false))
        ctx.stop()

        val paidByAlice = withDatabase { db ->
            val name = db.listCollectionNames().toList().first { it.startsWith("${collection}_") }
            db.getCollection<Document>(name)
                .find(
                    Filters.and(
                        Filters.eq("properties.args.customer.name", "alice"),
                        Filters.eq("properties.args.paid", true)
                    )
                )
                .toList()
        }

        val order = paidByAlice.single().get("properties", Document::class.java)
            .getList("args", Document::class.java).single()
        assertEquals(42L, order.getLong("id"))
        assertEquals(setOf("name"), order.get("customer", Document::class.java).keys)
    }

    @Test
    fun `the class is in loggerName, and source is stored only with includeLocation`() {
        fun logOneEvent(collection: String, extra: Map<String, Any>): Document {
            val ctx = startLoggerContext(mongoConfiguration(attributes(collection) + extra))
            // A per-class logger, as LogManager.getLogger() or a reified logger<T>() creates
            ctx.getLogger(MongoDbAppenderContainerTest::class.java).info("hello")
            ctx.stop()
            return firstLog(collection)
        }

        val default = logOneEvent(uniqueCollection("no_location"), emptyMap())
        assertEquals(MongoDbAppenderContainerTest::class.java.name, default.getString("loggerName"))
        assertFalse(default.containsKey("source"), "source should be left out: ${default.toJson()}")

        val located = logOneEvent(uniqueCollection("location"), mapOf("includeLocation" to true))
        val source = located.get("source", Document::class.java)
        assertEquals(MongoDbAppenderContainerTest::class.java.name, source.getString("className"))
        assertTrue(source.getInteger("lineNumber") > 0)
    }

    @Test
    fun `indexes are built once MongoDB is reachable, even if it wasn't when the collection was first used`() {
        // A server of its own: freezing the shared one would stall the other tests
        MongoDBContainer("mongo:8").use { server ->
            server.start()
            val collection = uniqueCollection("late")
            val name = RollingInterval.getCollectionName(collection, RollingInterval.Year)
            // While the server is frozen, every attempt gives up after half a second
            val url = "mongodb://${server.host}:${server.getMappedPort(27017)}/?directConnection=true" +
                    "&serverSelectionTimeoutMS=500&connectTimeoutMS=500&heartbeatFrequencyMS=500"
            val docker = server.dockerClient

            docker.pauseContainerCmd(server.containerId).exec()
            var paused = true
            val ctx = startLoggerContext(
                mongoConfiguration(
                    mapOf(
                        "connectionString" to url, "database" to DATABASE, "collection" to collection,
                        "rollingInterval" to "Year", "batchSize" to 10_000, "flushIntervalMs" to 600_000,
                    )
                )
            )
            try {
                // Long enough for the first index build to fail against the frozen server
                Thread.sleep(2_000)
                docker.unpauseContainerCmd(server.containerId).exec()
                paused = false

                val deadline = System.nanoTime() + 20_000_000_000L
                var keys: Set<Document>
                do {
                    keys = runBlocking {
                        MongoClient.create(url).use { client ->
                            runCatching {
                                client.getDatabase(DATABASE).getCollection<Document>(name).listIndexes().toList()
                                    .map { it.get("key", Document::class.java) }.toSet()
                            }.getOrDefault(emptySet())
                        }
                    }
                    if (Document("utcTimestamp", -1) in keys) break
                    Thread.sleep(250)
                } while (System.nanoTime() < deadline)
                assertTrue(Document("utcTimestamp", -1) in keys, "no utcTimestamp index on $name; indexes: $keys")
            } finally {
                if (paused) docker.unpauseContainerCmd(server.containerId).exec()
                ctx.stop()
            }
        }
    }

    @Test
    fun `collections get a utcTimestamp index plus one per indexedFields entry`() {
        val collection = uniqueCollection("indexed")
        val name = RollingInterval.getCollectionName(collection, RollingInterval.Year)
        val ctx = startLoggerContext(
            mongoConfiguration(
                attributes(collection) + mapOf("rollingInterval" to "Year", "indexedFields" to "level, loggerName")
            )
        )
        try {
            ctx.getLogger("indexed").info("hello")
            val expected = setOf(
                Document("_id", 1),
                Document("utcTimestamp", -1),
                Document("level", 1).append("utcTimestamp", -1),
                Document("loggerName", 1).append("utcTimestamp", -1),
            )

            // Indexes are built in the background so a large existing collection never stalls logging: poll
            val deadline = System.nanoTime() + 10_000_000_000L
            var keys: Set<Document>
            do {
                keys = withDatabase { db ->
                    db.getCollection<Document>(name).listIndexes().toList()
                        .map { it.get("key", Document::class.java) }.toSet()
                }
                if (keys == expected) break
                Thread.sleep(100)
            } while (System.nanoTime() < deadline)
            assertEquals(expected, keys)
        } finally {
            ctx.stop()
        }
    }

    private fun uniqueCollection(prefix: String) = "${prefix}_${System.nanoTime()}"

    private fun <T> withDatabase(block: suspend (MongoDatabase) -> T): T = runBlocking {
        MongoClient.create(mongo.connectionString).use { client -> block(client.getDatabase(DATABASE)) }
    }

    /** Sums every rolled collection (name_yyyyMMdd...) so a test crossing midnight still counts correctly. */
    private fun countLogs(collection: String): Long = withDatabase { db ->
        db.listCollectionNames().toList()
            .filter { it.startsWith("${collection}_") }
            .sumOf { db.getCollection<Document>(it).countDocuments() }
    }

    private fun firstLog(collection: String): Document = withDatabase { db ->
        val name = db.listCollectionNames().toList().first { it.startsWith("${collection}_") }
        db.getCollection<Document>(name).find().first()
    }
}
