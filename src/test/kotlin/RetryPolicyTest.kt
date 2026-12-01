package io.github.andyrub18

import com.mongodb.MongoCommandException
import com.mongodb.MongoSocketReadException
import com.mongodb.ServerAddress
import com.mongodb.client.MongoCollection
import io.github.andyrub18.mongo.LogEntry
import org.apache.logging.log4j.Level
import org.bson.BsonDocument
import org.bson.BsonDouble
import org.bson.BsonInt32
import org.bson.BsonString
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Retry decisions, checked against a fake collection whose inserts always fail with a given error. */
class RetryPolicyTest {

    /** A proxy of the driver's collection whose inserts always throw [error]; other methods aren't expected. */
    private class FailingCollection(error: Throwable) {
        val inserts = AtomicInteger()

        @Suppress("UNCHECKED_CAST")
        val collection = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(MongoCollection::class.java)
        ) { _, method, _ ->
            if (method.name != "insertMany") throw UnsupportedOperationException(method.name)
            inserts.incrementAndGet()
            throw error
        } as MongoCollection<BsonDocument>
    }

    private val batch = List(3) { LogEntry.fromLogEvent(logEvent("event $it")) }

    // Never started: flushBatchResilient only needs the drop counter
    private val appender = assertNotNull(
        MongoDbAppender.newBuilder()
            .setName("retry").setConnectionString("mongodb://unused").setDatabase("test").build()
    )

    private fun commandError(code: Int, codeName: String, message: String) = MongoCommandException(
        BsonDocument("ok", BsonDouble(0.0))
            .append("code", BsonInt32(code))
            .append("codeName", BsonString(codeName))
            .append("errmsg", BsonString(message)),
        ServerAddress()
    )

    @Test
    fun `a rejected command is dropped without retrying`() {
        // What w:2 against a standalone server returns
        val fake = FailingCollection(commandError(2, "BadValue", "cannot use 'w' > 1 when a host is not replicated"))

        appender.flushBatchResilient(fake.collection, batch)

        assertEquals(1, fake.inserts.get())
        assertEquals(3, appender.droppedEventCount)
    }

    @Test
    fun `a network error is retried until the attempts run out`() {
        val fake = FailingCollection(MongoSocketReadException("connection reset", ServerAddress()))

        appender.flushBatchResilient(fake.collection, batch)

        assertEquals(5, fake.inserts.get())
        assertEquals(3, appender.droppedEventCount)
    }

    @Test
    fun `a dropped batch is reported through Log4j's status logger`() {
        val badValue = commandError(2, "BadValue", "cannot use 'w' > 1 when a host is not replicated")

        val captured = captureStatus {
            appender.flushBatchResilient(FailingCollection(badValue).collection, batch)
        }

        val report = captured.single { it.message.formattedMessage.startsWith("MongoDbAppender retry ") }
        assertEquals(Level.ERROR, report.level)
        assertTrue(report.message.formattedMessage.endsWith("dropping 3 events"), report.message.formattedMessage)
        assertEquals(badValue, report.throwable)
    }

    @Test
    fun `a server error labelled retryable is retried`() {
        val error = commandError(189, "PrimarySteppedDown", "primary stepped down")
            .apply { addLabel("RetryableWriteError") }
        val fake = FailingCollection(error)

        appender.flushBatchResilient(fake.collection, batch)

        assertEquals(5, fake.inserts.get())
    }
}
