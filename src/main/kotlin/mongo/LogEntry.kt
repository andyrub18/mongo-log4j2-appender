package io.github.andyrub18.mongo

import io.github.andyrub18.helpers.BsonMapping
import io.github.andyrub18.helpers.sanitizeElementName
import io.github.andyrub18.helpers.toBsonValue
import io.github.andyrub18.helpers.withoutExcludedFields
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.message.MapMessage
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

                val props = safeOr(default = { BsonDocument() }) {
                    when (val msg = event.message) {
                        is StructuredDataMessage -> {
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

                        is MapMessage<*, *> -> {
                            val doc = BsonDocument()
                            for ((k, v) in msg.data) {
                                if (mapping.isExcluded(k)) continue
                                doc.append(k.toString().sanitizeElementName(), v.toBsonValueSafe(mapping))
                            }
                            doc
                        }

                        is ObjectMessage -> {
                            BsonDocument().append("object", msg.parameter.toBsonValueSafe(mapping))
                        }

                        is MultiformatMessage -> {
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
                            // Matched by class and message, not identity: a rewrite policy may hand over a separate
                            // copy in each place (a redacting one copies the exception to mask its message).
                            val thrown = msg.throwable
                            val params = msg.parameters?.let { p ->
                                val last = p.lastOrNull()
                                val sameException = thrown != null && (last === thrown ||
                                        (last is Throwable && last.javaClass == thrown.javaClass && last.message == thrown.message))
                                if (sameException) p.copyOf(p.size - 1) else p
                            }
                            if (params != null && params.isNotEmpty()) {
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
                    event.thrown?.let { t ->
                        BsonDocument()
                            .append("exceptionType", t::class.qualifiedName.toBsonValueSafe())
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
                        BsonString(t::class.qualifiedName ?: "Throwable")
                    ),
                    exception = null
                )
            }
        }
    }
}
