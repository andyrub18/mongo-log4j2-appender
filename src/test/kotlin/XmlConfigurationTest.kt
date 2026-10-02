package io.github.andyruban

import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

// Nothing listens on port 1; server selection gives up quickly so stop() stays fast. '&' escaped for XML.
private const val UNREACHABLE_MONGO_XML = "mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=200&amp;connectTimeoutMS=200"

/** The appender configured from log4j2.xml, the way applications will use it. */
class XmlConfigurationTest {

    @Test
    fun `timeZone is set as an attribute, literally or through a property`() {
        val ctx = startLoggerContextFromXml(
            """
            <Configuration status="ERROR">
              <Properties>
                <Property name="logZone">America/Port-au-Prince</Property>
              </Properties>
              <Appenders>
                <MongoDbAppender name="literal" connectionString="$UNREACHABLE_MONGO_XML" database="test"
                                 timeZone="America/Port-au-Prince"/>
                <MongoDbAppender name="substituted" connectionString="$UNREACHABLE_MONGO_XML" database="test"
                                 timeZone="${'$'}{logZone}"/>
              </Appenders>
              <Loggers>
                <Root level="INFO"/>
              </Loggers>
            </Configuration>
            """
        )
        try {
            val haiti = TimeZone.of("America/Port-au-Prince")
            assertEquals(haiti, assertNotNull(ctx.mongoAppender("literal")).timeZone)
            assertEquals(haiti, assertNotNull(ctx.mongoAppender("substituted")).timeZone)
        } finally {
            ctx.stop()
        }
    }
}
