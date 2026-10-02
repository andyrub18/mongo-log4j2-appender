package io.github.andyruban

import com.mongodb.MongoCommandException
import com.mongodb.MongoSocketReadException
import com.mongodb.ServerAddress
import com.mongodb.kotlin.client.coroutine.MongoCollection
import io.github.andyruban.mongo.LogEntry
import kotlinx.coroutines.runBlocking
import org.bson.BsonDocument
import org.bson.BsonDouble
import org.bson.BsonInt32
import org.bson.BsonString
import org.junit.jupiter.api.Test
import org.reactivestreams.Publisher
import org.reactivestreams.Subscription
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import com.mongodb.reactivestreams.client.MongoCollection as ReactiveMongoCollection

/** Retry decisions, checked against a fake collection whose inserts always fail with a given error. */
class RetryPolicyTest {

    /** Wraps a proxy of the driver's reactive collection, so the real Kotlin driver code path is used. */
    private class FailingCollection(error: Throwable) {
        val inserts = AtomicInteger()

        @Suppress("UNCHECKED_CAST")
        val collection = MongoCollection(
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ReactiveMongoCollection::class.java)) { _, method, _ ->
                if (method.name != "insertMany") throw UnsupportedOperationException(method.name)
                inserts.incrementAndGet()
                Publisher<Any> { subscriber ->
                    subscriber.onSubscribe(object : Subscription {
                        override fun request(n: Long) {}
                        override fun cancel() {}
                    })
                    subscriber.onError(error)
                }
            } as ReactiveMongoCollection<LogEntry>
        )
    }

    private val batch = List(3) { LogEntry.fromLogEvent(logEvent("event $it")) }

    // Never started: flushBatchResilient only needs the drop counter
    private val appender = assertNotNull(
        MongoDbAppender.newBuilder().setName("retry").setConnectionString("mongodb://unused").setDatabase("test").build()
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

        runBlocking { appender.flushBatchResilient(fake.collection, batch) }

        assertEquals(1, fake.inserts.get())
        assertEquals(3, appender.droppedEventCount)
    }

    @Test
    fun `a network error is retried until the attempts run out`() {
        val fake = FailingCollection(MongoSocketReadException("connection reset", ServerAddress()))

        runBlocking { appender.flushBatchResilient(fake.collection, batch) }

        assertEquals(5, fake.inserts.get())
        assertEquals(3, appender.droppedEventCount)
    }

    @Test
    fun `a server error labelled retryable is retried`() {
        val error = commandError(189, "PrimarySteppedDown", "primary stepped down")
            .apply { addLabel("RetryableWriteError") }
        val fake = FailingCollection(error)

        runBlocking { appender.flushBatchResilient(fake.collection, batch) }

        assertEquals(5, fake.inserts.get())
    }
}
