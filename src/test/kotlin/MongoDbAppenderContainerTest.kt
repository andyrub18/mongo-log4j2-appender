package io.github.andyruban

import com.mongodb.kotlin.client.coroutine.MongoClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.bson.Document
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.mongodb.MongoDBContainer
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val DATABASE = "appender_test"

/** End-to-end tests against a real MongoDB; skipped when Docker is not available. */
@Testcontainers(disabledWithoutDocker = true)
class MongoDbAppenderContainerTest {

    companion object {
        @Container
        @JvmField
        val mongo = MongoDBContainer("mongo:8")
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

    private fun uniqueCollection(prefix: String) = "${prefix}_${System.nanoTime()}"

    /** Sums every rolled collection (name_yyyyMMdd...) so a test crossing midnight still counts correctly. */
    private fun countLogs(collection: String): Long = runBlocking {
        MongoClient.create(mongo.connectionString).use { client ->
            val db = client.getDatabase(DATABASE)
            db.listCollectionNames().toList()
                .filter { it.startsWith("${collection}_") }
                .sumOf { db.getCollection<Document>(it).countDocuments() }
        }
    }

    private fun firstLog(collection: String): Document = runBlocking {
        MongoClient.create(mongo.connectionString).use { client ->
            val db = client.getDatabase(DATABASE)
            val name = db.listCollectionNames().toList().first { it.startsWith("${collection}_") }
            db.getCollection<Document>(name).find().first()
        }
    }
}
