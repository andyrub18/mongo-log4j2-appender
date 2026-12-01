package io.github.andyrub18

import com.mongodb.MongoClientSettings
import io.github.andyrub18.helpers.BsonMapping
import io.github.andyrub18.helpers.MAX_NESTING_DEPTH
import io.github.andyrub18.mongo.LogEntry
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.MarkerManager
import org.apache.logging.log4j.core.impl.Log4jLogEvent
import org.apache.logging.log4j.message.Message
import org.apache.logging.log4j.message.ObjectMessage
import org.apache.logging.log4j.message.ParameterizedMessage
import org.apache.logging.log4j.message.StringMapMessage
import org.apache.logging.log4j.message.StructuredDataMessage
import org.apache.logging.log4j.util.SortedArrayStringMap
import org.bson.BsonArray
import org.bson.BsonDocumentWriter
import org.bson.BsonType
import org.bson.codecs.EncoderContext
import org.bson.BsonBoolean
import org.bson.BsonDateTime
import org.bson.BsonDocument
import org.bson.BsonDouble
import org.bson.BsonInt32
import org.bson.BsonInt64
import org.bson.BsonNull
import org.bson.BsonString
import org.bson.BsonValue
import org.apache.logging.log4j.core.LogEvent
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.URI
import java.time.Instant
import java.time.Period
import java.time.ZoneId
import java.util.Locale
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.DoubleAdder
import java.util.concurrent.atomic.LongAdder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// internal = public on the JVM, so the reflective mapping is allowed to read the properties

/** A class that hides a secret in toString(), as many domain objects do. */
internal class Account(val owner: String, val password: String) {
    override fun toString() = "Account(owner=$owner, password=****)"
}

internal class Node(val name: String) {
    var next: Node? = null
}

class LogEntryMappingTest {

    @Test
    fun `objects are stored as nested documents by default`() {
        val entry = LogEntry.fromLogEvent(logEvent(ObjectMessage(Account("alice", "s3cret"))))

        assertEquals("alice", entry.properties.getDocument("object").getString("owner").value)
    }

    @Test
    fun `parameters of a formatted message are stored as nested documents`() {
        // logger.info("login {}", account)
        val entry = LogEntry.fromLogEvent(logEvent(ParameterizedMessage("login {}", Account("alice", "s3cret"))))

        assertEquals("alice", entry.properties.getArray("args")[0].asDocument().getString("owner").value)
    }

    @Test
    fun `a trailing exception is not repeated in the parameters`() {
        // log.error("payment failed for order {}", 42, e): Log4j makes e the event's exception
        val message = ParameterizedMessage("payment failed for order {}", 42, IllegalStateException("card declined"))

        val entry = LogEntry.fromLogEvent(logEvent(message))

        assertEquals(BsonArray(listOf(BsonInt32(42))), entry.properties["args"])
    }

    @Test
    fun `a trailing exception copied by a rewrite policy is not repeated in the parameters`() {
        // What a redacting RewritePolicy produces: the parameters and the event each hold their own masked copy
        fun maskedCopy() = IllegalStateException("card 411111******1111 declined")
        val rewritten = object : Message {
            override fun getFormattedMessage() = "payment 42 failed"
            override fun getParameters(): Array<Any?> = arrayOf(42, maskedCopy())
            override fun getThrowable(): Throwable = maskedCopy()
        }

        val entry = LogEntry.fromLogEvent(logEvent(rewritten))

        assertEquals(BsonArray(listOf(BsonInt32(42))), entry.properties["args"])
    }

    @Test
    fun `an exception used by a placeholder stays in the parameters`() {
        val cause = IllegalArgumentException("bad input")
        // log.error("rejected: {}", cause, e) -- the placeholder consumes cause, e is the event's exception
        val message = ParameterizedMessage("rejected: {}", cause, IllegalStateException("request failed"))

        val args = LogEntry.fromLogEvent(logEvent(message)).properties.getArray("args")

        assertEquals(1, args.size)
        assertEquals("bad input", args[0].asDocument().getString("message").value)
    }

    @Test
    fun `with serializeObjects off, objects are stored as toString`() {
        val entry = LogEntry.fromLogEvent(
            logEvent(ObjectMessage(Account("alice", "s3cret"))),
            BsonMapping(serializeObjects = false)
        )

        assertEquals(BsonString("Account(owner=alice, password=****)"), entry.properties["object"])
    }

    @Test
    fun `excluded fields are left out at every depth`() {
        val logged = mapOf(
            "user" to Account("alice", "s3cret"),
            "token" to "t1",
            "Password" to "p1",
            "items" to listOf(mapOf("apiToken" to "t2", "sku" to "A1")),
            "raw" to BsonDocument("password", BsonString("p2")).append("ok", BsonBoolean.TRUE),
        )

        val entry = LogEntry.fromLogEvent(
            logEvent(ObjectMessage(logged)),
            BsonMapping(excludeFields = listOf("password", "*token"))
        )

        val stored = entry.properties.getDocument("object")
        assertEquals(setOf("user", "items", "raw"), stored.keys)
        assertEquals(setOf("owner"), stored.getDocument("user").keys)
        assertEquals(setOf("sku"), stored.getArray("items")[0].asDocument().keys)
        assertEquals(setOf("ok"), stored.getDocument("raw").keys)
        val json = entry.properties.toJson()
        listOf("s3cret", "t1", "t2", "p1", "p2").forEach { assertFalse(json.contains(it), "$it was stored") }
    }

    @Test
    fun `excluded fields are left out of MapMessage data and the ThreadContext map`() {
        val event = Log4jLogEvent.newBuilder()
            .setLoggerName("test")
            .setLevel(Level.INFO)
            .setMessage(StringMapMessage().with("user", "alice").with("password", "s3cret"))
            .setContextData(SortedArrayStringMap().apply {
                putValue("requestId", "r1")
                putValue("sessionToken", "abc")
            })
            .build()

        val entry = LogEntry.fromLogEvent(event, BsonMapping(excludeFields = listOf("password", "*token")))

        assertEquals(setOf("user"), entry.properties.keys)
        assertEquals(setOf("requestId"), entry.contextMap.keys)
    }

    @Test
    fun `the caller location is only read when includeLocation is on`() {
        val real = logEvent("hello")
        var sourceCalls = 0
        // getSource() is what triggers Log4j's per-event stack walk, so count calls to it
        val counting = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(LogEvent::class.java)) { _, method, args ->
            if (method.name == "getSource") sourceCalls++
            method.invoke(real, *(args ?: emptyArray()))
        } as LogEvent

        val withoutLocation = LogEntry.fromLogEvent(counting)
        assertEquals(0, sourceCalls)
        assertNull(withoutLocation.source)

        val withLocation = LogEntry.fromLogEvent(counting, includeLocation = true)
        assertTrue(sourceCalls > 0)
        assertNotNull(withLocation.source)
    }

    @Test
    fun `java date types are stored as BSON dates and Byte as a number`() {
        val instant = java.time.Instant.parse("2026-10-02T14:30:00Z")
        val logged = mapOf(
            "instant" to instant,
            "zoned" to instant.atZone(java.time.ZoneId.of("America/Port-au-Prince")),
            "offset" to instant.atOffset(java.time.ZoneOffset.ofHours(-4)),
            "localDateTime" to java.time.LocalDateTime.parse("2026-10-02T14:30:00"), // read as UTC
            "date" to java.util.Date.from(instant),
            "sqlTimestamp" to java.sql.Timestamp.from(instant),
            "calendar" to java.util.Calendar.getInstance().apply { timeInMillis = instant.toEpochMilli() },
            "localDate" to java.time.LocalDate.parse("2026-10-02"),
            "byte" to 7.toByte(),
        )

        val stored = LogEntry.fromLogEvent(logEvent(ObjectMessage(logged))).properties.getDocument("object")

        listOf("instant", "zoned", "offset", "localDateTime", "date", "sqlTimestamp", "calendar").forEach {
            assertEquals(BsonDateTime(instant.toEpochMilli()), stored[it], it)
        }
        assertEquals(BsonString("2026-10-02"), stored["localDate"])
        assertEquals(BsonInt32(7), stored["byte"])
    }

    class Declined : RuntimeException("card declined")

    @Test
    fun `exceptionType is the JVM class name, as in the stack trace`() {
        // An anonymous class has no Kotlin qualified name; a nested one has a different one (Outer.Inner)
        for (thrown in listOf(object : IllegalStateException("boom") {}, Declined())) {
            val event = Log4jLogEvent.newBuilder()
                .setLoggerName("test")
                .setLevel(Level.ERROR)
                .setMessage(ParameterizedMessage("failed"))
                .setThrown(thrown)
                .build()

            val exception = assertNotNull(LogEntry.fromLogEvent(event).exception)

            assertEquals(BsonString(thrown.javaClass.name), exception["exceptionType"])
            assertTrue(exception.getString("stackTrace").value.startsWith(thrown.javaClass.name))
        }
    }

    @Test
    fun `structured data metadata is nested under sd so it can be queried`() {
        val message = StructuredDataMessage("Audit@32473", "login ok", "Audit").with("user", "alice")

        val properties = LogEntry.fromLogEvent(logEvent(message)).properties

        assertEquals(BsonString("alice"), properties["user"])
        assertEquals(
            BsonDocument("id", BsonString("Audit@32473"))
                .append("message", BsonString("login ok"))
                .append("type", BsonString("Audit")),
            properties["sd"]
        )
    }

    @Test
    fun `a cyclic object graph is cut off at the nesting limit`() {
        val a = Node("a")
        val b = Node("b")
        a.next = b
        b.next = a

        val entry = LogEntry.fromLogEvent(logEvent(ObjectMessage(a)))

        var value: BsonValue = entry.properties.getValue("object")
        var levels = 0
        while (value.isDocument) {
            levels++
            value = value.asDocument().getValue("next")
        }
        assertEquals(MAX_NESTING_DEPTH, levels)
        // The node past the limit is stored as its toString() instead of being walked
        assertTrue(value.isString)
    }

    // Java classes keep their state in private fields behind getters, records behind accessors

    /** The stored arguments of log.info("...", *params). */
    private fun storedArgs(vararg params: Any?, mapping: BsonMapping = BsonMapping.DEFAULT): BsonArray =
        LogEntry.fromLogEvent(logEvent(ParameterizedMessage("logged {}", *params)), mapping)
            .properties.getArray("args")

    @Test
    fun `a Java bean is stored by its getters`() {
        val placedAt = Instant.parse("2026-10-02T14:30:00Z")
        val order = JavaOrder(42, JavaCustomer("alice", "s3cret"), listOf("A1", "B2"), placedAt, true)

        val stored = storedArgs(order)[0].asDocument()

        // getNote() returns null and getStatus() throws: both are left out
        assertEquals(setOf("customer", "id", "items", "paid", "placedAt"), stored.keys)
        assertEquals(BsonInt64(42), stored["id"])
        assertEquals(BsonString("alice"), stored.getDocument("customer")["name"])
        assertEquals(BsonArray(listOf(BsonString("A1"), BsonString("B2"))), stored["items"])
        assertEquals(BsonDateTime(placedAt.toEpochMilli()), stored["placedAt"])
        assertEquals(BsonBoolean.TRUE, stored["paid"])
    }

    @Test
    fun `the getter of an excluded Java property is never called`() {
        JavaCustomer.PASSWORD_READS.set(0)

        val stored = storedArgs(
            JavaCustomer("alice", "s3cret"), mapping = BsonMapping(excludeFields = listOf("password"))
        )

        assertEquals(BsonDocument("name", BsonString("alice")), stored[0])
        assertEquals(0, JavaCustomer.PASSWORD_READS.get())
    }

    @Test
    fun `a Java record is stored by its components`() {
        assertEquals(
            BsonDocument("qty", BsonInt32(2)).append("sku", BsonString("A1")),
            storedArgs(JavaLine("A1", 2))[0]
        )
    }

    @Test
    fun `public fields of a Java class are stored`() {
        assertEquals(BsonDocument("x", BsonInt32(1)).append("y", BsonInt32(2)), storedArgs(JavaPoint(1, 2))[0])
    }

    @Test
    fun `a package-private Java class is stored by its getters`() {
        assertEquals(BsonDocument("code", BsonString("X7")), storedArgs(HiddenBean("X7"))[0])
    }

    @Test
    fun `an Optional is stored as its value`() {
        assertEquals(
            BsonArray(listOf(BsonDocument("qty", BsonInt32(2)).append("sku", BsonString("A1")), BsonNull.VALUE)),
            storedArgs(Optional.of(JavaLine("A1", 2)), Optional.empty<String>())
        )
    }

    // Calls made through a real logger, where garbage-free Log4j hands over a pooled event instead of the message

    @Test
    fun `log_info(obj) stores the object under object`() {
        val text: Any = "just text"

        val (byObject, byString) = entriesLoggedThrough { log ->
            log.info(Account("alice", "s3cret"))
            log.info(text) // a String passed as an object
        }

        val account = BsonDocument("owner", BsonString("alice")).append("password", BsonString("s3cret"))
        assertEquals(BsonDocument("object", account), byObject.properties)
        assertEquals(BsonDocument("object", BsonString("just text")), byString.properties)
    }

    @Test
    fun `log_error(e) stores e as the exception, not as a property`() {
        val boom = IllegalStateException("boom")

        val (byObject, byObjectMessage) = entriesLoggedThrough { log ->
            log.error(boom as Any) // what log.error(e) resolves to, in Kotlin and in Java
            log.error(ObjectMessage(boom))
        }

        for (entry in listOf(byObject, byObjectMessage)) {
            assertEquals(BsonDocument(), entry.properties)
            val exception = assertNotNull(entry.exception)
            assertEquals(BsonString("java.lang.IllegalStateException"), exception["exceptionType"])
            assertTrue(exception.getString("stackTrace").value.contains("\tat "), "no stack trace stored")
        }
    }

    @Test
    fun `a message with placeholders still stores its arguments under args`() {
        val (entry) = entriesLoggedThrough { log -> log.info("order {}", JavaLine("A1", 2)) }

        assertEquals(
            BsonDocument("qty", BsonInt32(2)).append("sku", BsonString("A1")),
            entry.properties.getArray("args").single()
        )
    }

    // JDK classes: their getters may have side effects, so they're never called

    @Test
    fun `JDK objects without a dedicated mapping are stored as their toString`() {
        val url = URI("https://example.com/orders/42").toURL()
        val address = InetSocketAddress.createUnresolved("db.example.com", 27017)

        assertEquals(
            BsonArray(
                listOf("https://example.com/orders/42", "fr_CA", "America/Port-au-Prince", address.toString(), "P3D")
                    .map(::BsonString)
            ),
            storedArgs(url, Locale.CANADA_FRENCH, ZoneId.of("America/Port-au-Prince"), address, Period.ofDays(3))
        )
    }

    @Test
    fun `atomic values and adders are stored as their current value`() {
        val adder = LongAdder().apply { add(3) }
        val doubleAdder = DoubleAdder().apply { add(1.5) }

        assertEquals(
            BsonArray(
                listOf(BsonInt32(5), BsonInt64(7), BsonBoolean.TRUE, BsonInt64(3), BsonDouble(1.5), BsonString("x"))
            ),
            storedArgs(AtomicInteger(5), AtomicLong(7), AtomicBoolean(true), adder, doubleAdder, AtomicReference("x"))
        )
    }

    @Test
    fun `map entries and exceptions passed as arguments keep their documents`() {
        val entry = mapOf("k" to "v").entries.single()
        val cause = IllegalArgumentException("bad input")

        // Not last, so Log4j doesn't take cause for the event's exception
        val args = storedArgs(entry, cause, "last")

        assertEquals(BsonDocument("key", BsonString("k")).append("value", BsonString("v")), args[0])
        assertEquals(BsonString("bad input"), args[1].asDocument()["message"])
    }

    // Kotlin classes: property names, kinds and order as Kotlin declares them, not as the bytecode suggests

    @Test
    fun `Kotlin properties keep their declared names, and only public properties are stored`() {
        val stored = storedArgs(KotlinNaming(true, 3, "u", "n", "is"))[0].asDocument()

        // isActive/isName have getters isActive()/isName(); xCoord and URL have getXCoord()/getURL().
        // Left out: internal and private properties, an uninitialised lateinit, companion members.
        assertEquals(
            listOf("URL", "computed", "counter", "isActive", "isName", "issue", "jvmField", "lazyValue", "xCoord"),
            stored.keys.toList()
        )
        assertEquals(BsonBoolean.TRUE, stored["isActive"])
        assertEquals(BsonString("c-3"), stored["computed"])
    }

    @Test
    fun `functions of a Kotlin class are never called, even when named like getters`() {
        KotlinNaming.functionCalls = 0

        storedArgs(KotlinNaming(true, 3, "u", "n", "is"))

        assertEquals(0, KotlinNaming.functionCalls)
    }

    @Test
    fun `a Kotlin class's own properties come first, then inherited ones`() {
        val stored = storedArgs(KotlinChild())[0].asDocument()

        assertEquals(listOf("overridable", "own", "inherited"), stored.keys.toList())
        assertEquals(BsonString("child"), stored["overridable"])
    }

    @Test
    fun `interface properties, objects and stdlib classes are read like any Kotlin class`() {
        val args = storedArgs(KotlinWithInterface(), KotlinSingleton, Pair("a", 1), "last")

        assertEquals(BsonDocument("label", BsonString("L")), args[0])
        assertEquals(BsonDocument("name", BsonString("single")), args[1])
        assertEquals(BsonDocument("first", BsonString("a")).append("second", BsonInt32(1)), args[2])
    }

    @Test
    fun `a Kotlin exception passed as an argument stores its properties, message and cause`() {
        val declined = KotlinDeclined(52).apply { initCause(IllegalStateException("root")) }

        val stored = storedArgs(declined, "last")[0].asDocument()

        assertEquals(listOf("code", "cause", "message"), stored.keys.toList())
        assertEquals(BsonInt32(52), stored["code"])
        assertEquals(BsonDocument("message", BsonString("root")), stored["cause"])
        assertEquals(BsonString("card declined"), stored["message"])
    }

    @Test
    fun `a private Kotlin class is stored by its properties, like a package-private Java class`() {
        // kotlin-reflect refused to read it, and stored {}
        assertEquals(BsonDocument("p", BsonString("pp")), storedArgs(privateKotlinObject())[0])
    }

    @Test
    fun `a value class property is stored as the value class, not its underlying value`() {
        assertEquals(
            BsonDocument("price", BsonDocument("cents", BsonInt64(250))),
            storedArgs(KotlinWithValue(Money(250), null))[0]
        )
    }

    // kotlinx-datetime values, for applications that use the library

    @Test
    fun `kotlinx-datetime values are stored like their java_time counterparts`() {
        val args = storedArgs(
            kotlinx.datetime.LocalDateTime(2026, 10, 2, 14, 30),
            kotlinx.datetime.LocalDate(2026, 10, 2),
            kotlinx.datetime.LocalTime(14, 30),
            kotlinx.datetime.DatePeriod(years = 1, months = 2, days = 3),
            kotlinx.datetime.DateTimePeriod(hours = 4, minutes = 5),
            kotlinx.datetime.TimeZone.of("America/Port-au-Prince"),
        )

        assertEquals(BsonDateTime(Instant.parse("2026-10-02T14:30:00Z").toEpochMilli()), args[0])
        assertEquals(BsonString("2026-10-02"), args[1])
        assertEquals(BsonString("14:30"), args[2])
        assertEquals(
            BsonDocument("years", BsonInt32(1)).append("months", BsonInt32(2)).append("days", BsonInt32(3)),
            args[3]
        )
        val periodFields = listOf("years", "months", "days", "hours", "minutes", "seconds", "nanoseconds")
        assertEquals(
            periodFields.zip(listOf(0, 0, 0, 4, 5, 0, 0)),
            args[4].asDocument().map { (k, v) -> k to v.asInt32().value }
        )
        assertEquals(BsonString("America/Port-au-Prince"), args[5])
    }

    // The stored document

    /** An entry with every optional field: marker, source, exception, context data. */
    private fun fullEntry(): LogEntry {
        val failure = IllegalStateException("card declined")
        val event = Log4jLogEvent.newBuilder()
            .setLoggerName("com.example.orders.OrderService")
            .setLevel(Level.ERROR)
            .setMarker(MarkerManager.getMarker("AUDIT"))
            .setMessage(ParameterizedMessage("payment failed for order {}", 42, failure))
            .setThrown(failure)
            .setContextData(SortedArrayStringMap(mapOf("requestId" to "7f3c2a")))
            .setSource(StackTraceElement("com.example.orders.OrderService", "place", "OrderService.kt", 7))
            .setThreadName("http-nio-8080-exec-3")
            .setThreadId(41)
            .setThreadPriority(5)
            .build()
        return LogEntry.fromLogEvent(event, includeLocation = true)
    }

    @Test
    fun `the stored document has fixed fields, order and BSON types`() {
        val full = fullEntry().toDocument()

        assertEquals(
            listOf(
                "_id" to BsonType.OBJECT_ID, "utcTimestamp" to BsonType.DATE_TIME, "level" to BsonType.STRING,
                "loggerName" to BsonType.STRING, "threadName" to BsonType.STRING, "threadId" to BsonType.INT64,
                "threadPriority" to BsonType.INT32, "marker" to BsonType.STRING, "source" to BsonType.DOCUMENT,
                "contextMap" to BsonType.DOCUMENT, "renderedMessage" to BsonType.STRING,
                "properties" to BsonType.DOCUMENT, "exception" to BsonType.DOCUMENT,
            ),
            full.map { (k, v) -> k to v.bsonType }
        )
        // marker, source and exception are left out when there are none
        assertEquals(
            listOf(
                "_id", "utcTimestamp", "level", "loggerName", "threadName", "threadId", "threadPriority",
                "contextMap", "renderedMessage", "properties",
            ),
            LogEntry.fromLogEvent(logEvent("plain text")).toDocument().keys.toList()
        )
    }

    @Test
    fun `toDocument writes exactly what the driver's data class codec writes`() {
        val codec = MongoClientSettings.getDefaultCodecRegistry().get(LogEntry::class.java)

        for (entry in listOf(fullEntry(), LogEntry.fromLogEvent(logEvent("plain text")))) {
            val written = BsonDocument()
            codec.encode(BsonDocumentWriter(written), entry, EncoderContext.builder().build())

            assertEquals(written, entry.toDocument())
            assertEquals(written.keys.toList(), entry.toDocument().keys.toList())
        }
    }
}
