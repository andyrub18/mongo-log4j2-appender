package io.github.andyrub18.mongo

import io.github.andyrub18.helpers.BsonMapping
import io.github.andyrub18.helpers.sanitizeElementName
import io.github.andyrub18.helpers.toBsonValue
import io.github.andyrub18.helpers.withoutExcludedFields
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.message.MapMessage
import org.apache.logging.log4j.message.Message
import org.apache.logging.log4j.message.MultiformatMessage
import org.apache.logging.log4j.message.ObjectMessage
import org.apache.logging.log4j.message.StructuredDataMessage
import org.apache.logging.log4j.status.StatusLogger
import org.bson.*
import org.bson.codecs.pojo.annotations.BsonId
import org.bson.types.ObjectId
import kotlin.collections.iterator
import kotlin.time.Clock
import kotlin.time.Instant

internal data class LogEntry(
    // Assigned here rather than by the driver at encode time, so re-sending a batch whose first attempt
    // landed hits a duplicate _id instead of storing every event twice
    @param:BsonId
    val id: ObjectId = ObjectId(),
    val utcTimestamp: BsonDateTime,
    val level: String,
    val loggerName: String,
    val threadName: String,
    val threadId: Long,
    val threadPriority: Int,
    val marker: String?,
    // Null (left out of the stored document) unless the appender has includeLocation="true"
    val source: BsonDocument?,
    val contextMap: BsonDocument,
    val renderedMessage: String,
    val properties: BsonDocument,
    val exception: BsonDocument?
) {
    /**
     * The document stored in MongoDB. Its field names, order and BSON types are a contract (README, "Stored
     * documents"): `_id`, then the fields in the order declared above, with marker, source and exception left
     * out when they're null.
     */
    fun toDocument(): BsonDocument {
        val doc = BsonDocument()
            .append("_id", BsonObjectId(id))
            .append("utcTimestamp", utcTimestamp)
            .append("level", BsonString(level))
            .append("loggerName", BsonString(loggerName))
            .append("threadName", BsonString(threadName))
            .append("threadId", BsonInt64(threadId))
            .append("threadPriority", BsonInt32(threadPriority))
        marker?.let { doc.append("marker", BsonString(it)) }
        source?.let { doc.append("source", it) }
        doc.append("contextMap", contextMap)
            .append("renderedMessage", BsonString(renderedMessage))
            .append("properties", properties)
        exception?.let { doc.append("exception", it) }
        return doc
    }

    companion object {
        private val statusLogger = StatusLogger.getLogger()

        // Lazy default avoids eager allocations on the success path
        private inline fun <reified T> safeOr(default: () -> T, block: () -> T): T =
            try {
                block()
            } catch (_: Throwable) {
                default()
            }

        private fun Any?.toBsonValueSafe(mapping: BsonMapping = BsonMapping.DEFAULT): BsonValue =
            try {
                this.toBsonValue(mapping)
            } catch (t: Throwable) {
                BsonString("<mapping-error:${t::class.simpleName ?: "Throwable"}>")
            }

        // Stands for "not an object message" in loggedObject, since the logged object itself may be null
        private val NO_OBJECT = Any()

        /**
         * The object of log.info(obj), or [NO_OBJECT]. Log4j wraps it in an ObjectMessage or, in garbage-free
         * mode (the default outside web apps), in a reusable message that it copies into a pooled event. That
         * arrives here as a message with one parameter and no format; a String logged as an object is its
         * own format.
         */
        // Message.getFormat is deprecated in recent Log4j 2 releases, but once a message has been copied into a
        // pooled event nothing else tells log.info(obj) from log.info("{}", obj)
        @Suppress("DEPRECATION")
        private fun Message.loggedObject(): Any? {
            if (this is ObjectMessage) return parameter
            if (this is MultiformatMessage) return NO_OBJECT
            val params = parameters ?: return NO_OBJECT
            if (params.size != 1) return NO_OBJECT
            val format = format
            return if (format == null || format === params[0]) params[0] else NO_OBJECT
        }

        // Matched by class and message, not only identity: a rewrite policy may hand over a separate copy in
        // each place (a redacting one copies the exception to mask its message)
        private fun Throwable.isSameExceptionAs(other: Throwable): Boolean =
            this === other || (javaClass == other.javaClass && message == other.message)

        /**
         * @param includeLocation read the caller's location (class, method, file, line). For synchronous
         *   loggers Log4j computes it on demand by walking the stack, on the logging thread, for every event;
         *   when false the event's source is never touched and `source` is left out of the document.
         */
        internal fun fromLogEvent(
            event: LogEvent,
            mapping: BsonMapping = BsonMapping.DEFAULT,
            includeLocation: Boolean = INCLUDE_LOCATION
        ): LogEntry {
            return try {
                val ts = safeOr(
                    default = { Clock.System.now().toBsonValueSafe() as BsonDateTime }
                ) {
                    Instant.fromEpochMilliseconds(event.timeMillis).toBsonValueSafe() as BsonDateTime
                }

                val src = if (!includeLocation) null else safeOr(default = { BsonDocument() }) {
                    BsonDocument()
                        .append("className", event.source?.className.toBsonValueSafe())
                        .append("methodName", event.source?.methodName.toBsonValueSafe())
                        .append("fileName", event.source?.fileName.toBsonValueSafe())
                        .append("lineNumber", event.source?.lineNumber.toBsonValueSafe())
                }

                val ctx = safeOr(default = { BsonDocument() }) {
                    val data = event.contextData.toMap()
                    if (data.isEmpty()) BsonDocument() else BsonDocument().also { doc ->
                        for ((k, v) in data) {
                            if (mapping.isExcluded(k)) continue
                            doc.append(k.sanitizeElementName(), v.toBsonValueSafe(mapping))
                        }
                    }
                }

                // The object of log.info(obj) or log.error(e), or NO_OBJECT for any other kind of message
                val loggedObject = safeOr(default = { NO_OBJECT }) { event.message.loggedObject() }
                // log.error(e) hands e over as the message's object, not as the event's exception (Log4j does that
                // only for log.error("text", e)), so Log4j's own layouts print no stack trace for it. Stored here as
                // the exception all the same.
                val exception: Throwable? = event.thrown ?: (loggedObject as? Throwable)

                val props = safeOr(default = { BsonDocument() }) {
                    val msg = event.message
                    when {
                        msg is StructuredDataMessage -> {
                            val doc = BsonDocument()
                            for ((k, v) in msg.data) {
                                if (mapping.isExcluded(k)) continue
                                doc.append(k.toString().sanitizeElementName(), v.toBsonValueSafe(mapping))
                            }
                            // Nested, not "sd.id": MongoDB reads a dot in a query as a path step, so a field
                            // literally named "sd.id" cannot be matched by properties.sd.id
                            doc.append(
                                "sd", BsonDocument()
                                    .append("id", msg.id?.toString().toBsonValueSafe()) // e.g. "Audit@32473"
                                    .append("message", msg.format.toBsonValueSafe())
                                    .append("type", msg.type.toBsonValueSafe())
                            )
                            doc
                        }

                        msg is MapMessage<*, *> -> {
                            val doc = BsonDocument()
                            for ((k, v) in msg.data) {
                                if (mapping.isExcluded(k)) continue
                                doc.append(k.toString().sanitizeElementName(), v.toBsonValueSafe(mapping))
                            }
                            doc
                        }

                        loggedObject !== NO_OBJECT -> {
                            // An exception is stored once, under exception
                            val isTheException = loggedObject is Throwable && exception != null &&
                                    loggedObject.isSameExceptionAs(exception)
                            if (isTheException) BsonDocument()
                            else BsonDocument().append("object", loggedObject.toBsonValueSafe(mapping))
                        }

                        msg is MultiformatMessage -> {
                            val json = safeOr(default = { null }) { msg.getFormattedMessage(arrayOf("JSON")) }
                            if (json.isNullOrBlank()) BsonDocument()
                            else if (json[0] != '{' && json[0] != '[') BsonDocument()
                            else safeOr(default = { BsonDocument() }) {
                                BsonDocument.parse(json).withoutExcludedFields(mapping).asDocument()
                            }
                        }

                        else -> {
                            // A trailing exception (log.error("x {}", id, e)) stays in the parameters even though
                            // Log4j treats it as the event's exception; it is stored once, under exception.
                            val thrown = msg.throwable
                            val params = msg.parameters?.let { p ->
                                val last = p.lastOrNull()
                                val trailing = thrown != null && last is Throwable && last.isSameExceptionAs(thrown)
                                if (trailing) p.copyOf(p.size - 1) else p
                            }
                            if (!params.isNullOrEmpty()) {
                                val arr = BsonArray()
                                for (p in params) arr.add(p.toBsonValueSafe(mapping))
                                BsonDocument().append("args", arr)
                            } else {
                                BsonDocument()
                            }
                        }
                    }.takeIf { it.isNotEmpty() } ?: BsonDocument()
                }

                val exDoc = safeOr(default = { null }) {
                    exception?.let { t ->
                        BsonDocument()
                            .append("exceptionType", t.javaClass.name.toBsonValueSafe())
                            .append("message", (t.message ?: "").toBsonValueSafe())
                            .append("stackTrace", t.stackTraceToString().toBsonValueSafe())
                    }
                }

                LogEntry(
                    utcTimestamp = ts,
                    level = event.level.name(),
                    loggerName = event.loggerName,
                    threadName = event.threadName,
                    threadId = event.threadId,
                    threadPriority = event.threadPriority,
                    marker = event.marker?.name,
                    source = src,
                    contextMap = ctx,
                    renderedMessage = event.message.formattedMessage,
                    properties = props,
                    exception = exDoc
                )
            } catch (t: Throwable) {
                // Contain failures and keep the worker alive
                statusLogger.error("MongoDbAppender mapping error", t)
                val ts = Instant.fromEpochMilliseconds(event.timeMillis).toBsonValueSafe() as BsonDateTime
                LogEntry(
                    utcTimestamp = ts,
                    level = event.level.name(),
                    loggerName = event.loggerName,
                    threadName = event.threadName,
                    threadId = event.threadId,
                    threadPriority = event.threadPriority,
                    marker = event.marker?.name,
                    source = null,
                    contextMap = BsonDocument(),
                    renderedMessage = safeOr(default = { "<format-error>" }) { event.message.formattedMessage },
                    properties = BsonDocument().append(
                        "mappingError",
                        BsonString(t.javaClass.name)
                    ),
                    exception = null
                )
            }
        }
    }
}
