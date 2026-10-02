package io.github.andyruban

import io.github.andyruban.helpers.MAX_NESTING_DEPTH
import io.github.andyruban.mongo.LogEntry
import org.apache.logging.log4j.message.ObjectMessage
import org.apache.logging.log4j.message.ParameterizedMessage
import org.bson.BsonString
import org.bson.BsonValue
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// internal = public on the JVM, so the opt-in reflective path is allowed to read the properties

/** A class that hides a secret in toString(), as many domain objects do. */
internal class Account(val owner: String, val password: String) {
    override fun toString() = "Account(owner=$owner, password=****)"
}

internal class Node(val name: String) {
    var next: Node? = null
}

class LogEntryMappingTest {

    @Test
    fun `objects are stored as their toString by default`() {
        val entry = LogEntry.fromLogEvent(logEvent(ObjectMessage(Account("alice", "s3cret"))))

        assertEquals(BsonString("Account(owner=alice, password=****)"), entry.properties["object"])
        assertFalse(entry.properties.toJson().contains("s3cret"))
    }

    @Test
    fun `parameters of a formatted message follow the same rule`() {
        // logger.info("login {}", account)
        val entry = LogEntry.fromLogEvent(logEvent(ParameterizedMessage("login {}", Account("alice", "s3cret"))))

        assertEquals(BsonString("Account(owner=alice, password=****)"), entry.properties.getArray("args")[0])
    }

    @Test
    fun `serializeObjects stores public properties field by field`() {
        val entry = LogEntry.fromLogEvent(logEvent(ObjectMessage(Account("alice", "s3cret"))), serializeObjects = true)

        val account = entry.properties.getDocument("object")
        assertEquals("alice", account.getString("owner").value)
        // Exactly why this mode is opt-in
        assertEquals("s3cret", account.getString("password").value)
    }

    @Test
    fun `a cyclic object graph is cut off at the nesting limit`() {
        val a = Node("a")
        val b = Node("b")
        a.next = b
        b.next = a

        val entry = LogEntry.fromLogEvent(logEvent(ObjectMessage(a)), serializeObjects = true)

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
}
