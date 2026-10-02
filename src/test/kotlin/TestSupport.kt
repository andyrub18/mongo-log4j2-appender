package io.github.andyruban

import org.apache.logging.log4j.Level
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.config.Configuration
import org.apache.logging.log4j.core.config.ConfigurationSource
import org.apache.logging.log4j.core.config.builder.api.ConfigurationBuilderFactory
import org.apache.logging.log4j.core.config.xml.XmlConfiguration
import org.apache.logging.log4j.core.impl.Log4jLogEvent
import org.apache.logging.log4j.message.Message
import org.apache.logging.log4j.message.SimpleMessage
import java.io.ByteArrayInputStream
import java.util.UUID

internal const val APPENDER_NAME = "mongo"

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

internal fun logEvent(message: Message): LogEvent =
    Log4jLogEvent.newBuilder()
        .setLoggerName("test")
        .setLevel(Level.INFO)
        .setMessage(message)
        .build()
