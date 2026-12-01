package io.github.andyrub18

import io.github.andyrub18.mongo.LogEntry
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.Logger
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.Configuration
import org.apache.logging.log4j.core.config.ConfigurationSource
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilderFactory
import org.apache.logging.log4j.core.config.xml.XmlConfiguration
import org.apache.logging.log4j.core.impl.Log4jLogEvent
import org.apache.logging.log4j.message.Message
import org.apache.logging.log4j.message.SimpleMessage
import org.apache.logging.log4j.status.StatusData
import org.apache.logging.log4j.status.StatusListener
import org.apache.logging.log4j.status.StatusLogger
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

internal const val APPENDER_NAME = "mongo"

/**
 * The entries [block] produces when it logs through a real Log4j logger. Unlike a hand-built LogEvent, this
 * takes the path an application's calls take: in garbage-free mode (the default outside web apps) the
 * message arrives inside a pooled, reused event, so each entry is made on the logging thread, as
 * MongoDbAppender does.
 */
internal fun entriesLoggedThrough(block: (Logger) -> Unit): List<LogEntry> {
    val entries = CopyOnWriteArrayList<LogEntry>()
    val ctx = LoggerContext("logged-${UUID.randomUUID()}").also { it.start() }
    try {
        val capture = object : AbstractAppender("capture", null, null, true, emptyArray()) {
            override fun append(event: LogEvent) {
                entries += LogEntry.fromLogEvent(event)
            }
        }
        capture.start()
        ctx.configuration.addAppender(capture)
        ctx.configuration.rootLogger.addAppender(capture, Level.ALL, null)
        ctx.configuration.rootLogger.level = Level.ALL
        ctx.updateLoggers()
        block(ctx.getLogger("logged"))
    } finally {
        ctx.stop()
    }
    return entries
}

/** Runs [block] and returns what Log4j's status logger received meanwhile, at WARN and above. */
internal fun captureStatus(block: () -> Unit): List<StatusData> = watchStatus { received ->
    block()
    received
}

/**
 * Runs [block] with the messages Log4j's status logger receives while it runs, at WARN and above. The list
 * grows as messages arrive, so [block] can wait for one with [awaitStatus].
 */
internal fun <T> watchStatus(block: (received: List<StatusData>) -> T): T {
    val received = CopyOnWriteArrayList<StatusData>()
    val listener = object : StatusListener {
        override fun log(data: StatusData) {
            received += data
        }

        override fun getStatusLevel(): Level = Level.WARN
        override fun close() {}
    }
    StatusLogger.getLogger().registerListener(listener)
    try {
        return block(received)
    } finally {
        StatusLogger.getLogger().removeListener(listener)
    }
}

/** The first message in [received] that matches [predicate], waiting up to [timeout] for one; null if none came. */
internal fun awaitStatus(
    received: List<StatusData>,
    timeout: Duration,
    predicate: (StatusData) -> Boolean
): StatusData? {
    val deadline = System.nanoTime() + timeout.toNanos()
    while (true) {
        received.firstOrNull(predicate)?.let { return it }
        if (System.nanoTime() - deadline >= 0) return null
        Thread.sleep(Duration.ofMillis(10))
    }
}

/** The status message as Log4j formats it, with its exception's text if it has one. */
internal val StatusData.text: String
    get() = message.formattedMessage + (throwable?.let { " | $it" } ?: "")

/**
 * Builds a configuration the same way Log4j does from XML: the appender is created by Log4j's plugin
 * machinery from string attributes, so missing attributes behave exactly as in a real config file.
 */
internal fun mongoConfiguration(attributes: Map<String, Any>): Configuration {
    val builder = ConfigurationBuilderFactory.newConfigurationBuilder()
    builder.setStatusLevel(Level.ERROR)
    builder.setConfigurationName("mongo-appender-test")
    val appender = builder.newAppender(APPENDER_NAME, "MongoDbAppender")
    attributes.forEach { (key, value) -> appender.addAttribute(key, value.toString()) }
    builder.add(appender)
    builder.add(builder.newRootLogger(Level.INFO).add(builder.newAppenderRef(APPENDER_NAME)))
    return builder.build(false)
}

/** A private context per test, so tests never share or leak the global LoggerContext. */
internal fun startLoggerContext(configuration: Configuration): LoggerContext =
    LoggerContext("test-${UUID.randomUUID()}").also { it.start(configuration) }

/** Parses [xml] exactly as Log4j parses a log4j2.xml file. */
internal fun startLoggerContextFromXml(xml: String): LoggerContext {
    val ctx = LoggerContext("test-${UUID.randomUUID()}")
    ctx.start(XmlConfiguration(ctx, ConfigurationSource(ByteArrayInputStream(xml.trimIndent().toByteArray()))))
    return ctx
}

internal fun LoggerContext.mongoAppender(name: String = APPENDER_NAME): MongoDbAppender? =
    configuration.getAppender<MongoDbAppender>(name)

internal fun logEvent(message: String): LogEvent = logEvent(SimpleMessage(message))

/** An event logged at [instant] (ISO-8601, e.g. "2026-10-02T03:59:59.900Z") rather than now. */
internal fun logEventAt(instant: String, message: String): LogEvent =
    Log4jLogEvent.newBuilder()
        .setLoggerName("test")
        .setLevel(Level.INFO)
        .setMessage(SimpleMessage(message))
        .setTimeMillis(java.time.Instant.parse(instant).toEpochMilli())
        .build()

internal fun logEvent(message: Message): LogEvent = logEvent("test", Level.INFO, message)

internal fun logEvent(loggerName: String, level: Level, message: String): LogEvent =
    logEvent(loggerName, level, SimpleMessage(message))

private fun logEvent(loggerName: String, level: Level, message: Message): LogEvent =
    Log4jLogEvent.newBuilder()
        .setLoggerName(loggerName)
        .setLevel(level)
        .setMessage(message)
        .build()
